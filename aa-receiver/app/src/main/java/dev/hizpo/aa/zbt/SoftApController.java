package dev.hizpo.aa.zbt;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import dev.hizpo.aa.AaPrefs;

/**
 * Manages the Android 10 SoftAP hotspot on ap0/wlan1/wlan0 for wireless Android Auto.
 */
public final class SoftApController {
    private static final String TAG = "206SoftAp";
    private static final String[] AP_IFACES = {"ap0", "wlan1", "wlan0"};

    public static final class ApInfo {
        public final String ssid;
        public final String password;
        public final String ipAddress;
        public final String bssid;
        public final boolean dynamic;

        ApInfo(String ssid, String password, String ipAddress, String bssid, boolean dynamic) {
            this.ssid = ssid;
            this.password = password;
            this.ipAddress = ipAddress;
            this.bssid = bssid;
            this.dynamic = dynamic;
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
    private final Object reservationLock = new Object();
    private final List<WifiManager.LocalOnlyHotspotReservation> closedReservations = new ArrayList<>();
    private volatile WifiManager.LocalOnlyHotspotReservation localOnlyReservation;
    private volatile CountDownLatch activeLatch;
    private volatile boolean fiveGhzFailed;
    private volatile boolean tetheringConfigDenied;
    private final AtomicLong startGen = new AtomicLong();
    private volatile long restoreWifiGen = -1L;
    private final Runnable restoreWifiTask = this::restoreWifiIfStillStopped;
    private final Runnable restoreWifiRetryTask = this::restoreWifiIfStillStopped;
    private final Supplier<IfaceAddr> addrSupplier;

    private static long elapsedMs() {
        long t = SystemClock.elapsedRealtime();
        return t > 0L ? t : (System.nanoTime() / 1_000_000L);
    }

    private void restoreWifiIfStillStopped() {
        if (startGen.get() != restoreWifiGen || isActive()) return;
        try {
            if (wifi != null && !wifi.isWifiEnabled()) wifi.setWifiEnabled(true);
        } catch (RuntimeException ignored) { }
    }

    public SoftApController(Context context) {
        this.app = context.getApplicationContext();
        this.wifi = app.getSystemService(WifiManager.class);
        this.cm = app.getSystemService(ConnectivityManager.class);
        android.content.SharedPreferences prefs = AaPrefs.get(app);
        String savedSsid = prefs != null ? prefs.getString("ap_ssid", "") : "";
        String savedPass = prefs != null ? prefs.getString("ap_pass", "") : "";
        if (savedSsid.isEmpty() || savedPass.length() < 8) {
            SecureRandom rng = new SecureRandom();
            savedSsid = String.format("206_AA_%04X", rng.nextInt(0x10000));
            String chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
            StringBuilder pw = new StringBuilder(12);
            for (int i = 0; i < 12; i++) pw.append(chars.charAt(rng.nextInt(chars.length())));
            savedPass = pw.toString();
            if (prefs != null) {
                prefs.edit().putString("ap_ssid", savedSsid).putString("ap_pass", savedPass).apply();
            }
        }
        this.defaultSsid = savedSsid;
        this.defaultPassword = savedPass;
        this.addrSupplier = SoftApController::getSoftApAddr;
    }

    SoftApController(
            WifiManager wifi,
            ConnectivityManager cm,
            String defaultSsid,
            String defaultPassword,
            Supplier<IfaceAddr> addrSupplier) {
        this.app = null;
        this.wifi = wifi;
        this.cm = cm;
        this.defaultSsid = defaultSsid;
        this.defaultPassword = defaultPassword;
        this.addrSupplier = addrSupplier != null ? addrSupplier : SoftApController::getSoftApAddr;
    }

    boolean isTetheringConfigDenied() {
        return tetheringConfigDenied;
    }

    boolean isReservationRetained(WifiManager.LocalOnlyHotspotReservation res) {
        synchronized (reservationLock) {
            return closedReservations.contains(res);
        }
    }

    int closedReservationCount() {
        synchronized (reservationLock) {
            return closedReservations.size();
        }
    }

    public void cancelStart() {
        startGen.incrementAndGet();
        CountDownLatch l = activeLatch;
        if (l != null) l.countDown();
    }

    public boolean isActive() {
        return localOnlyReservation != null || isWifiApEnabled();
    }

    @SuppressWarnings("deprecation")
    public ApInfo startBlocking(long timeoutMs, BooleanSupplier stillRequested) {
        if (wifi == null || cm == null) return null;
        final long gen = startGen.incrementAndGet();
        // A detach can cancel the attempt while RFCOMM negotiation is starting,
        // before this controller has allocated a generation or installed its latch.
        if (!stillRequested.getAsBoolean()) return null;
        main.removeCallbacks(restoreWifiTask);
        main.removeCallbacks(restoreWifiRetryTask);
        closeLocalOnlyReservation();

        if (isWifiApEnabled()) {
            stopTetheringAndWait(1500L, gen);
            if (startGen.get() != gen) return null;
        }

        try {
            if (wifi.isWifiEnabled()) {
                wifi.setWifiEnabled(false);
                long offDeadline = elapsedMs() + 1500L;
                while (startGen.get() == gen && wifi.isWifiEnabled() && elapsedMs() < offDeadline) {
                    try { Thread.sleep(50); } catch (InterruptedException e) { break; }
                }
            }
        } catch (RuntimeException ignored) { }
        if (startGen.get() != gen) return null;

        if (!tetheringConfigDenied) {
            boolean firstBand5Ghz = !fiveGhzFailed;
            ApInfo tetherAp = tryTetheringPath(firstBand5Ghz, Math.min(timeoutMs, 3800L), gen);
            if (tetherAp != null) return tetherAp;
            if (startGen.get() != gen) {
                stopTetheringQuietly();
                return null;
            }
            if (!tetheringConfigDenied) {
                if (firstBand5Ghz) fiveGhzFailed = true;

                stopTetheringAndWait(1200L, gen);
                if (startGen.get() != gen) return null;

                tetherAp = tryTetheringPath(!firstBand5Ghz, Math.min(timeoutMs, 3500L), gen);
                if (tetherAp != null) {
                    if (!firstBand5Ghz) fiveGhzFailed = false;
                    return tetherAp;
                }
                if (startGen.get() != gen) {
                    stopTetheringQuietly();
                    return null;
                }

                stopTetheringAndWait(1000L, gen);
                if (startGen.get() != gen) return null;
            }
            Log.w(TAG, tetheringConfigDenied
                    ? "Tethering AP config denied, trying LocalOnlyHotspot"
                    : "Tethering SoftAP did not become active, trying LocalOnlyHotspot");
        } else {
            Log.i(TAG, "Skipping tethering SoftAP (config denied), trying LocalOnlyHotspot");
        }
        return startLocalOnlyHotspotBlocking(timeoutMs, gen);
    }

    private ApInfo tryTetheringPath(boolean prefer5Ghz, long waitMs, long gen) {
        boolean haveCreds = configureOrReadAp(prefer5Ghz);
        if (!haveCreds || startGen.get() != gen || !startTetheringDirect(gen)) {
            Log.w(TAG, "Tethering path unavailable (5GHz=" + prefer5Ghz + " haveCreds=" + haveCreds + ")");
            return null;
        }
        long deadline = elapsedMs() + waitMs;
        while (startGen.get() == gen && elapsedMs() < deadline) {
            if (isWifiApEnabled() && !wifi.isWifiEnabled()) {
                IfaceAddr addr = addrSupplier.get();
                if (addr != null) {
                    Log.i(TAG, "SoftAP ready (tether 5GHz=" + prefer5Ghz + " iface=" + addr.name
                            + "): ssid=" + activeSsid + " ip=" + addr.ip + " bssid=" + addr.mac);
                    return new ApInfo(activeSsid, activePassword, addr.ip, addr.mac, false);
                }
            }
            try { Thread.sleep(75); } catch (InterruptedException e) { break; }
        }
        return null;
    }

    public void stop(boolean restoreWifi) {
        long stopGen = startGen.incrementAndGet();
        CountDownLatch l = activeLatch;
        if (l != null) l.countDown();
        main.removeCallbacks(restoreWifiTask);
        main.removeCallbacks(restoreWifiRetryTask);
        closeLocalOnlyReservation();
        stopTetheringQuietly();
        if (restoreWifi && wifi != null) {
            restoreWifiGen = stopGen;
            main.postDelayed(restoreWifiTask, 700L);
            main.postDelayed(restoreWifiRetryTask, 1600L);
        }
    }

    private void stopTetheringAndWait(long waitMs, long gen) {
        stopTetheringQuietly();
        long deadline = elapsedMs() + waitMs;
        while (startGen.get() == gen && isWifiApEnabled() && elapsedMs() < deadline) {
            try { Thread.sleep(50); } catch (InterruptedException e) { break; }
        }
    }

    private void closeLocalOnlyReservation() {
        closeLocalOnlyReservationMatching(null, true);
    }

    private void closeLocalOnlyReservationIf(WifiManager.LocalOnlyHotspotReservation expected) {
        if (expected == null) return;
        closeLocalOnlyReservationMatching(expected, false);
    }

    private void closeLocalOnlyReservationMatching(
            WifiManager.LocalOnlyHotspotReservation expected, boolean any) {
        WifiManager.LocalOnlyHotspotReservation res = null;
        synchronized (reservationLock) {
            if (localOnlyReservation != null && (any || localOnlyReservation == expected)) {
                res = localOnlyReservation;
                localOnlyReservation = null;
                // Retain closed reservations for the process lifetime so Android 10's
                // LocalOnlyHotspotReservation.finalize() never runs and stops a newer hotspot.
                closedReservations.add(res);
            }
        }
        if (res != null) {
            try { res.close(); } catch (Exception ignored) { }
        }
    }

    private void stopTetheringQuietly() {
        if (cm != null) {
            try {
                cm.getClass().getMethod("stopTethering", int.class).invoke(cm, 0);
            } catch (Exception e) {
                Log.w(TAG, "stopTethering failed: " + e);
            }
        }
    }

    private static boolean isSecurityException(Throwable t) {
        return t instanceof SecurityException
                || (t instanceof InvocationTargetException && t.getCause() instanceof SecurityException);
    }

    @SuppressWarnings("deprecation")
    private boolean configureOrReadAp(boolean prefer5Ghz) {
        boolean setDenied = false;
        try {
            WifiConfiguration cfg = new WifiConfiguration();
            cfg.SSID = defaultSsid;
            cfg.preSharedKey = defaultPassword;
            if (cfg.allowedKeyManagement != null) {
                cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA2_PSK);
            }
            try {
                WifiConfiguration.class.getField("apBand").setInt(cfg, prefer5Ghz ? 1 : 0);
            } catch (Throwable ignored) { }
            Method setApCfg = wifi.getClass().getMethod("setWifiApConfiguration", WifiConfiguration.class);
            boolean ok = Boolean.TRUE.equals(setApCfg.invoke(wifi, cfg));
            if (!ok && prefer5Ghz) {
                try { WifiConfiguration.class.getField("apBand").setInt(cfg, 0); } catch (Throwable ignored) { }
                ok = Boolean.TRUE.equals(setApCfg.invoke(wifi, cfg));
            }
            if (ok) {
                activeSsid = defaultSsid;
                activePassword = defaultPassword;
                return true;
            }
        } catch (InvocationTargetException e) {
            setDenied = isSecurityException(e);
            Log.w(TAG, "setWifiApConfiguration failed: " + e.getCause());
        } catch (Exception e) {
            setDenied = isSecurityException(e);
            Log.w(TAG, "setWifiApConfiguration failed: " + e);
        }

        // Fallback: read existing system SoftAP configuration
        boolean getDenied = false;
        try {
            Method getApCfg = wifi.getClass().getMethod("getWifiApConfiguration");
            WifiConfiguration existing = (WifiConfiguration) getApCfg.invoke(wifi);
            if (existing != null && existing.SSID != null && !existing.SSID.isEmpty()) {
                activeSsid = stripQuotes(existing.SSID);
                activePassword = existing.preSharedKey != null ? existing.preSharedKey : "";
                Log.i(TAG, "Using existing SoftAP config ssid=" + activeSsid);
                return true;
            }
        } catch (InvocationTargetException e) {
            getDenied = isSecurityException(e);
            Log.w(TAG, "getWifiApConfiguration failed: " + e.getCause());
        } catch (Exception e) {
            getDenied = isSecurityException(e);
            Log.w(TAG, "getWifiApConfiguration failed: " + e);
        }

        if (setDenied && getDenied) {
            tetheringConfigDenied = true;
        }
        return false;
    }

    private boolean startTetheringDirect(long gen) {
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
        activeLatch = latch;
        try {
            if (startGen.get() != gen) return false;
            Field f = ConnectivityManager.class.getDeclaredField("mService");
            f.setAccessible(true);
            Object iCm = f.get(cm);
            Method m = iCm.getClass().getMethod(
                    "startTethering", int.class, ResultReceiver.class, boolean.class, String.class);
            m.invoke(iCm, 0, rr, false, app != null ? app.getOpPackageName() : "dev.hizpo.aa");
            latch.await(3000L, TimeUnit.MILLISECONDS);
            return startGen.get() == gen && (started.get() || isWifiApEnabled());
        } catch (InvocationTargetException e) {
            Log.w(TAG, "IConnectivityManager.startTethering failed: " + e.getCause());
        } catch (Exception e) {
            Log.w(TAG, "IConnectivityManager.startTethering failed: " + e);
        } finally {
            if (activeLatch == latch) activeLatch = null;
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private ApInfo startLocalOnlyHotspotBlocking(long timeoutMs, long gen) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        final WifiManager.LocalOnlyHotspotReservation[] owned =
                new WifiManager.LocalOnlyHotspotReservation[1];
        activeLatch = latch;
        try {
            if (startGen.get() != gen) return null;
            wifi.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                    boolean accepted;
                    boolean shouldCloseRejected = false;
                    synchronized (reservationLock) {
                        accepted = (startGen.get() == gen);
                        if (accepted) {
                            WifiManager.LocalOnlyHotspotReservation previous = localOnlyReservation;
                            localOnlyReservation = reservation;
                            owned[0] = reservation;
                            if (previous != null && previous != reservation) {
                                // Retain overwritten reservation without calling close(), because
                                // Android 10 LocalOnlyHotspotReservation.close() tears down the
                                // hotspot for the whole caller PID and would kill the new reservation.
                                closedReservations.add(previous);
                            }
                        } else if (reservation != null) {
                            closedReservations.add(reservation);
                            shouldCloseRejected = (localOnlyReservation == null);
                        }
                    }
                    if (!accepted) {
                        if (shouldCloseRejected) {
                            try { reservation.close(); } catch (Exception ignored) { }
                        }
                        latch.countDown();
                        return;
                    }
                    WifiConfiguration cfg = reservation != null ? reservation.getWifiConfiguration() : null;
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
        } finally {
            if (activeLatch == latch) activeLatch = null;
        }
        if (!ok.get() || startGen.get() != gen) {
            closeLocalOnlyReservationIf(owned[0]);
            return null;
        }

        long deadline = elapsedMs() + Math.min(timeoutMs, 5000L);
        while (startGen.get() == gen && elapsedMs() < deadline) {
            if (!wifi.isWifiEnabled()) {
                IfaceAddr addr = addrSupplier.get();
                if (addr != null) {
                    Log.i(TAG, "SoftAP ready (localOnly iface=" + addr.name
                            + "): ssid=" + activeSsid + " ip=" + addr.ip + " bssid=" + addr.mac);
                    return new ApInfo(activeSsid, activePassword, addr.ip, addr.mac, true);
                }
            }
            try { Thread.sleep(75); } catch (InterruptedException e) { break; }
        }
        if (startGen.get() != gen) {
            Log.w(TAG, "LocalOnlyHotspot cancelled while waiting for SoftAP IPv4");
        } else {
            Log.w(TAG, "LocalOnlyHotspot timed out waiting for SoftAP IPv4");
        }
        closeLocalOnlyReservationIf(owned[0]);
        return null;
    }

    private boolean isWifiApEnabled() {
        try {
            Method m = wifi.getClass().getMethod("isWifiApEnabled");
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

    static final class IfaceAddr {
        final String name;
        final String ip;
        final String mac;

        IfaceAddr(String name, String ip, String mac) {
            this.name = name;
            this.ip = ip;
            this.mac = mac;
        }
    }

    private static IfaceAddr getSoftApAddr() {
        for (String name : AP_IFACES) {
            try {
                NetworkInterface nif = NetworkInterface.getByName(name);
                if (nif == null || !nif.isUp()) continue;
                byte[] hw = nif.getHardwareAddress();
                if (hw == null || hw.length != 6) continue;
                String mac = String.format("%02X:%02X:%02X:%02X:%02X:%02X",
                        hw[0], hw[1], hw[2], hw[3], hw[4], hw[5]);
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return new IfaceAddr(name, a.getHostAddress(), mac);
                    }
                }
            } catch (Exception ignored) { }
        }
        return null;
    }
}
