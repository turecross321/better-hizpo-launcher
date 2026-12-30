package dev.hizpo.companion;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.telephony.CellSignalStrength;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthNr;
import android.telephony.CellSignalStrengthWcdma;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

/**
 * Captures a fast (&lt;5 ms), zero-extra-permission phone telemetry snapshot for the head unit:
 * authoritative clock/timezone, battery/charging state, validated cellular/internet connectivity,
 * and companion capability flags.
 */
public final class PhoneTelemetry {
    public static final List<String> DEFAULT_CAPABILITIES = Collections.unmodifiableList(Arrays.asList(
            "ai_bridge",
            "adb_tunnel",
            "time_sync",
            "phone_telemetry",
            "weather_proxy",
            "internet_proxy",
            "fuel_prices",
            "road_hazards",
            "send_to_car",
            "traffic_proxy"
    ));
    public static final List<String> CAPABILITIES = DEFAULT_CAPABILITIES;

    public static final class Snapshot {
        public final long epochMs;
        public final String tzId;
        public final int utcOffsetMs;
        public final boolean dstActive;
        public final int batteryPct;
        public final boolean charging;
        public final String chargeType;
        public final double batteryTempC;
        public final boolean hasInternet;
        public final String networkType;
        public final int signalLevel;
        public final String phoneName;
        public final String companionVersion;
        public final List<String> capabilities;

        Snapshot(
                long epochMs,
                String tzId,
                int utcOffsetMs,
                boolean dstActive,
                int batteryPct,
                boolean charging,
                String chargeType,
                double batteryTempC,
                boolean hasInternet,
                String networkType,
                int signalLevel,
                String phoneName,
                String companionVersion,
                List<String> capabilities) {
            this.epochMs = epochMs;
            this.tzId = tzId;
            this.utcOffsetMs = utcOffsetMs;
            this.dstActive = dstActive;
            this.batteryPct = batteryPct;
            this.charging = charging;
            this.chargeType = chargeType;
            this.batteryTempC = batteryTempC;
            this.hasInternet = hasInternet;
            this.networkType = networkType;
            this.signalLevel = signalLevel;
            this.phoneName = phoneName;
            this.companionVersion = companionVersion;
            this.capabilities = capabilities;
        }

        public boolean hasCapability(String cap) {
            return cap != null && capabilities.contains(cap);
        }

        public JsonArray capabilitiesJson() {
            JsonArray arr = new JsonArray();
            for (String c : capabilities) {
                arr.add(c);
            }
            return arr;
        }

        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("epochMs", epochMs);
            obj.addProperty("tzId", tzId);
            obj.addProperty("utcOffsetMs", utcOffsetMs);
            obj.addProperty("dstActive", dstActive);
            obj.addProperty("batteryPct", batteryPct);
            obj.addProperty("charging", charging);
            obj.addProperty("chargeType", chargeType);
            obj.addProperty("batteryTempC", batteryTempC);
            obj.addProperty("hasInternet", hasInternet);
            obj.addProperty("networkType", networkType);
            obj.addProperty("signalLevel", signalLevel);
            obj.addProperty("phoneName", phoneName);
            obj.addProperty("companionVersion", companionVersion);
            obj.add("capabilities", capabilitiesJson());
            return obj;
        }
    }

    private final Context appCtx;
    private final ConnectivityManager cm;
    private final TelephonyManager tm;
    private final WifiTracker wifiTracker;
    private final Prefs prefs;
    private final String companionVersion;

    public PhoneTelemetry(Context ctx, WifiTracker wifiTracker, Prefs prefs) {
        this.appCtx = ctx.getApplicationContext();
        this.cm = (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.tm = (TelephonyManager) appCtx.getSystemService(Context.TELEPHONY_SERVICE);
        this.wifiTracker = wifiTracker;
        this.prefs = prefs;
        this.companionVersion = resolveVersionName(appCtx);
    }

    /** Captures a fresh local telemetry snapshot in under 5 ms. */
    public Snapshot capture() {
        long nowMs = System.currentTimeMillis();
        TimeZone tz = TimeZone.getDefault();

        int batteryPct = -1;
        boolean charging = false;
        String chargeType = "none";
        double batteryTempC = 0.0;
        try {
            Intent bat = appCtx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bat != null) {
                int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                batteryPct = computeBatteryPct(level, scale);

                int plugged = bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                int status = bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                chargeType = mapPluggedType(plugged);
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || (status == BatteryManager.BATTERY_STATUS_FULL && plugged > 0)
                        || (plugged > 0 && status != BatteryManager.BATTERY_STATUS_DISCHARGING);

                int tempTenths = bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                if (tempTenths != Integer.MIN_VALUE) {
                    batteryTempC = Math.round(tempTenths) / 10.0;
                }
            }
        } catch (Exception ignored) {}

        ConnectivityInfo netInfo = readConnectivity();
        String phoneName = formatPhoneName(Build.MANUFACTURER, Build.MODEL);

        return buildSnapshot(
                nowMs,
                tz,
                batteryPct,
                charging,
                chargeType,
                batteryTempC,
                netInfo.hasInternet,
                netInfo.networkType,
                netInfo.signalLevel,
                phoneName,
                companionVersion,
                DEFAULT_CAPABILITIES
        );
    }

    /**
     * Returns the best validated non-car internet {@link Network} (preferring cellular when the
     * head-unit Wi-Fi is active, or validated home Wi-Fi when on LAN), or {@code null}.
     */
    public Network findInternetNetwork() {
        if (cm == null) return null;
        try {
            Network huWifi = wifiTracker != null ? wifiTracker.getWifiNetwork() : null;
            Network cellular = null;
            Network otherValidated = null;

            Network active = cm.getActiveNetwork();
            if (active != null && isValidatedInternet(active)) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(active);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    return active;
                }
                if (!active.equals(huWifi)) {
                    otherValidated = active;
                }
            }

            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network net : all) {
                    if (!isValidatedInternet(net)) continue;
                    NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                    if (nc == null) continue;
                    if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        cellular = net;
                        break;
                    }
                    if (otherValidated == null && !net.equals(huWifi)) {
                        otherValidated = net;
                    }
                }
            }

            if (cellular != null) return cellular;
            if (otherValidated != null) return otherValidated;
            if (huWifi != null && isValidatedInternet(huWifi)) return huWifi;
        } catch (Exception ignored) {}
        return null;
    }

    private boolean isValidatedInternet(Network net) {
        if (cm == null || net == null) return false;
        try {
            NetworkCapabilities nc = cm.getNetworkCapabilities(net);
            return nc != null
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Exception e) {
            return false;
        }
    }

    private static final class ConnectivityInfo {
        final boolean hasInternet;
        final String networkType;
        final int signalLevel;

        ConnectivityInfo(boolean hasInternet, String networkType, int signalLevel) {
            this.hasInternet = hasInternet;
            this.networkType = networkType;
            this.signalLevel = signalLevel;
        }
    }

    private ConnectivityInfo readConnectivity() {
        Network internetNet = findInternetNetwork();
        if (internetNet == null || cm == null) {
            return new ConnectivityInfo(false, "Offline", 0);
        }

        NetworkCapabilities nc = null;
        try {
            nc = cm.getNetworkCapabilities(internetNet);
        } catch (Exception ignored) {}

        if (nc == null) {
            return new ConnectivityInfo(true, "Offline", 0);
        }

        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            String type = resolveCellularType();
            int level = resolveCellularSignalLevel();
            return new ConnectivityInfo(true, type, level);
        }

        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            int level = 0;
            if (Build.VERSION.SDK_INT >= 29) {
                int rssi = nc.getSignalStrength();
                if (rssi != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) {
                    level = rssiDbmToLevel(rssi);
                }
            }
            return new ConnectivityInfo(true, "Wi-Fi", level);
        }

        return new ConnectivityInfo(true, "Wi-Fi", 0);
    }

    private String resolveCellularType() {
        if (tm == null) return "LTE";
        try {
            if (appCtx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                    == PackageManager.PERMISSION_GRANTED) {
                @SuppressWarnings("MissingPermission")
                int dataType = tm.getDataNetworkType();
                String mapped = mapTelephonyNetworkType(dataType);
                if (!"Offline".equals(mapped)) return mapped;
            }
        } catch (Exception ignored) {}

        try {
            SignalStrength ss = tm.getSignalStrength();
            if (ss != null) {
                List<CellSignalStrength> cells = ss.getCellSignalStrengths();
                if (cells != null) {
                    for (CellSignalStrength cell : cells) {
                        if (cell instanceof CellSignalStrengthNr) return "5G";
                    }
                    for (CellSignalStrength cell : cells) {
                        if (cell instanceof CellSignalStrengthLte) return "LTE";
                    }
                    for (CellSignalStrength cell : cells) {
                        if (cell instanceof CellSignalStrengthWcdma) return "3G";
                    }
                }
            }
        } catch (Exception ignored) {}

        return "LTE";
    }

    private int resolveCellularSignalLevel() {
        if (tm == null) return 0;
        try {
            SignalStrength ss = tm.getSignalStrength();
            if (ss != null) {
                return clampSignalLevel(ss.getLevel());
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private static String resolveVersionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.trim().isEmpty()) {
                return pi.versionName.trim();
            }
        } catch (Exception ignored) {}
        return "0.1";
    }

    /** Pure factory for deterministic construction and unit testing. */
    static Snapshot buildSnapshot(
            long epochMs,
            TimeZone tz,
            int batteryPct,
            boolean charging,
            String chargeType,
            double batteryTempC,
            boolean hasInternet,
            String networkType,
            int signalLevel,
            String phoneName,
            String companionVersion,
            List<String> capabilities) {
        TimeZone effectiveTz = tz != null ? tz : TimeZone.getTimeZone("UTC");
        int offsetMs = effectiveTz.getOffset(epochMs);
        boolean dst = effectiveTz.inDaylightTime(new Date(epochMs));
        return new Snapshot(
                epochMs,
                effectiveTz.getID(),
                offsetMs,
                dst,
                batteryPct,
                charging,
                chargeType != null ? chargeType : "none",
                batteryTempC,
                hasInternet,
                networkType != null ? networkType : "Offline",
                clampSignalLevel(signalLevel),
                phoneName != null ? phoneName : "Android Phone",
                companionVersion != null ? companionVersion : "0.1",
                capabilities != null ? capabilities : DEFAULT_CAPABILITIES
        );
    }

    static String formatPhoneName(String manufacturer, String model) {
        String mfg = manufacturer != null ? manufacturer.trim() : "";
        String mod = model != null ? model.trim() : "";
        if (mfg.isEmpty() && mod.isEmpty()) return "Android Phone";
        if (mfg.isEmpty()) return mod;
        if (mod.isEmpty()) return mfg;
        if (mod.toLowerCase().startsWith(mfg.toLowerCase())) return mod;
        return mfg + " " + mod;
    }

    static int computeBatteryPct(int level, int scale) {
        if (level < 0 || scale <= 0) return -1;
        return Math.max(0, Math.min(100, Math.round((level * 100f) / scale)));
    }

    static String mapPluggedType(int plugged) {
        if (plugged == BatteryManager.BATTERY_PLUGGED_USB) return "usb";
        if (plugged == BatteryManager.BATTERY_PLUGGED_AC) return "ac";
        if (plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS) return "wireless";
        if (plugged == BatteryManager.BATTERY_PLUGGED_DOCK) return "ac";
        return "none";
    }

    static String mapTelephonyNetworkType(int dataNetworkType) {
        switch (dataNetworkType) {
            case TelephonyManager.NETWORK_TYPE_NR:
                return "5G";
            case TelephonyManager.NETWORK_TYPE_LTE:
            case TelephonyManager.NETWORK_TYPE_IWLAN:
                return "LTE";
            case TelephonyManager.NETWORK_TYPE_UMTS:
            case TelephonyManager.NETWORK_TYPE_HSDPA:
            case TelephonyManager.NETWORK_TYPE_HSUPA:
            case TelephonyManager.NETWORK_TYPE_HSPA:
            case TelephonyManager.NETWORK_TYPE_HSPAP:
            case TelephonyManager.NETWORK_TYPE_EVDO_0:
            case TelephonyManager.NETWORK_TYPE_EVDO_A:
            case TelephonyManager.NETWORK_TYPE_EVDO_B:
            case TelephonyManager.NETWORK_TYPE_EHRPD:
            case TelephonyManager.NETWORK_TYPE_TD_SCDMA:
            case TelephonyManager.NETWORK_TYPE_GPRS:
            case TelephonyManager.NETWORK_TYPE_EDGE:
            case TelephonyManager.NETWORK_TYPE_CDMA:
            case TelephonyManager.NETWORK_TYPE_1xRTT:
            case TelephonyManager.NETWORK_TYPE_IDEN:
                return "3G";
            case TelephonyManager.NETWORK_TYPE_UNKNOWN:
            default:
                return "Offline";
        }
    }

    static int rssiDbmToLevel(int rssiDbm) {
        if (rssiDbm >= -55) return 4;
        if (rssiDbm >= -67) return 3;
        if (rssiDbm >= -78) return 2;
        if (rssiDbm >= -89) return 1;
        return 0;
    }

    static int clampSignalLevel(int level) {
        return Math.max(0, Math.min(4, level));
    }
}
