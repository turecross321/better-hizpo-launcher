package dev.hizpo.launcher;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityOptions;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;

/**
 * Bridge between 206 Home and our standalone wireless Android Auto receiver ({@code dev.hizpo.aa}).
 */
final class AndroidAuto {
    private AndroidAuto() {}

    static final String PACKAGE = "dev.hizpo.aa";
    static final String ACTION_STATE = "dev.hizpo.aa.STATE";
    private static final String PROJECTION_ACTIVITY = "dev.hizpo.aa.ProjectionActivity";

    /** The value of the {@code aa} feed while a phone session is being negotiated. */
    static final String CONNECTING = "connecting";

    /** Canonical AAP CH_INPUT keycodes advertised in aa-receiver ServiceDiscovery. */
    static final int KEY_CALL = 5;
    static final int KEY_ENDCALL = 6;
    static final int KEY_SEARCH = 84;
    static final int KEY_VOICE = 231;
    static final int KEY_TEL = 0x10001;
    static final int KEY_NAV = 0x10002;
    static final int KEY_MEDIA = 0x10004;

    private static volatile boolean connected;
    static volatile String localBtName = "";

    static void setConnected(boolean value) {
        connected = value;
    }

    static boolean isConnected() {
        return connected;
    }

    static boolean installed(Context c) {
        if (c == null) return false;
        try {
            return c.getPackageManager().getApplicationInfo(PACKAGE, 0).enabled;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** Wakes the AA receiver service with full config extras without bringing projection forward. */
    static boolean wake(Context c, HomeState s) {
        if (c == null) return false;
        try {
            Intent i = new Intent("dev.hizpo.aa.action.START")
                    .setComponent(new ComponentName(PACKAGE, "dev.hizpo.aa.AaService"));
            putConfigExtras(i, s);
            if (s != null) i.putExtra("autoConnect", s.autoConnect);
            c.getApplicationContext().startForegroundService(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Requests the AA receiver to connect (via Bluetooth if idle, or Wi-Fi bootstrap if ready). */
    static void connect(Context c, HomeState s) {
        if (c == null) return;
        Intent i = new Intent("dev.hizpo.aa.action.CONNECT")
                .setComponent(new ComponentName(PACKAGE, "dev.hizpo.aa.AaService"));
        putConfigExtras(i, s);
        try {
            c.getApplicationContext().startForegroundService(i);
        } catch (RuntimeException e) {
            c.getApplicationContext().sendBroadcast(
                    new Intent("dev.hizpo.aa.action.CONNECT").setPackage(PACKAGE));
        }
    }

    private static void putConfigExtras(Intent i, HomeState s) {
        if (s == null) return;
        i.putExtra("density", s.aaDensity)
                .putExtra("driverPos", s.aaDockRight ? 1 : 0)
                .putExtra("videoRes", s.aaRes)
                .putExtra("videoFps", s.aaFps)
                .putExtra("night", s.night);
    }

    /** Asks the AA receiver to re-emit its current {@link #ACTION_STATE} broadcast. */
    static void queryState(Context c) {
        if (c == null) return;
        c.getApplicationContext().sendBroadcast(
                new Intent("dev.hizpo.aa.action.QUERY_STATE").setPackage(PACKAGE));
    }

    /** Tears down the active AA session; optionally restores station Wi-Fi if SoftAP was active. */
    static void disconnect(Context c) {
        disconnect(c, true);
    }

    static void disconnect(Context c, boolean restoreWifiAfter) {
        if (c == null) return;
        c.getApplicationContext().sendBroadcast(new Intent("dev.hizpo.aa.action.DISCONNECT")
                .setPackage(PACKAGE)
                .putExtra("restoreWifi", restoreWifiAfter));
    }

    /** Hides the AA projection activity without disconnecting an active session. */
    static void hide(Context c) {
        if (c == null) return;
        c.getApplicationContext().sendBroadcast(
                new Intent("dev.hizpo.aa.action.HIDE").setPackage(PACKAGE));
    }

    /** Notifies the AA receiver of reverse camera state so it yields video focus cleanly. */
    static void sendBackcar(Context c, boolean active) {
        if (c == null) return;
        c.getApplicationContext().sendBroadcast(new Intent("dev.hizpo.aa.action.BACKCAR")
                .setPackage(PACKAGE).putExtra("active", active));
    }

    /** Syncs the launcher's "Connect automatically" preference to the AA receiver. */
    static void setAutoConnect(Context c, boolean allow) {
        if (c == null) return;
        c.getApplicationContext().sendBroadcast(new Intent("dev.hizpo.aa.action.CONFIG")
                .setPackage(PACKAGE).putExtra("autoConnect", allow));
    }

    /** Pushes display/stream configuration to the AA receiver. */
    static void sendConfig(Context c, int density, boolean dockRight, int videoRes, int videoFps) {
        sendConfig(c, density, dockRight, videoRes, videoFps, false);
    }

    /** Pushes display/stream configuration to the AA receiver, optionally reconnecting fast to apply. */
    static void sendConfig(Context c, int density, boolean dockRight, int videoRes, int videoFps, boolean applyNow) {
        if (c == null) return;
        c.getApplicationContext().sendBroadcast(new Intent("dev.hizpo.aa.action.CONFIG")
                .setPackage(PACKAGE)
                .putExtra("density", density)
                .putExtra("driverPos", dockRight ? 1 : 0)
                .putExtra("videoRes", videoRes)
                .putExtra("videoFps", videoFps)
                .putExtra("applyNow", applyNow));
    }

    /** Syncs night mode sensor with the car's headlights. */
    static void setNightMode(Context c, boolean night) {
        if (c == null) return;
        c.getApplicationContext().sendBroadcast(new Intent("dev.hizpo.aa.action.NIGHT_MODE")
                .setPackage(PACKAGE).putExtra("night", night));
    }

    /** Sends a standard Android media keycode to the active AA receiver. */
    static void sendMediaKey(Context c, int keyCode) {
        if (c == null) return;
        c.getApplicationContext().sendBroadcast(new Intent("dev.hizpo.aa.action.MEDIA_KEY")
                .setPackage(PACKAGE).putExtra("keyCode", keyCode));
    }

    /** Opens the AA projection screen with a smooth enter/exit transition. */
    static boolean open(Context c) {
        if (c == null) return false;
        Bundle animOpts = c instanceof Activity
                ? ActivityOptions.makeCustomAnimation(c, R.anim.aa_enter, R.anim.aa_exit).toBundle()
                : null;
        try {
            c.startActivity(new Intent(Intent.ACTION_MAIN)
                    .setComponent(new ComponentName(PACKAGE, PROJECTION_ACTIVITY))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), animOpts);
            if (c instanceof Activity) {
                ((Activity) c).overridePendingTransition(R.anim.aa_enter, R.anim.aa_exit);
            }
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) {
            return false;
        }
    }

    static String title(String mode) {
        return "Android Auto";
    }

    static String how(String mode) {
        if (mode == null) return "";
        if (mode.endsWith("wireless")) return "wireless";
        if (mode.endsWith("wired")) return "USB";
        return "";
    }

    static String describe(String mode) {
        String how = how(mode);
        return how.isEmpty() ? title(mode) : title(mode) + " · " + how;
    }

    /** Negotiated AAP video width matching {@code dev.hizpo.aa.protocol.ServiceDiscovery#videoWidth}. */
    static int videoWidth(int res) {
        return res == 1 ? 800 : (res == 3 ? 1920 : 1280);
    }

    /** Negotiated AAP video height matching {@code dev.hizpo.aa.protocol.ServiceDiscovery#videoHeight}. */
    static int videoHeight(int res) {
        return res == 1 ? 480 : (res == 3 ? 1080 : 720);
    }

    private static java.lang.reflect.Method getProperty;

    @SuppressLint("PrivateApi")
    static String property(String name) {
        try {
            if (getProperty == null) {
                getProperty = Class.forName("android.os.SystemProperties").getMethod("get", String.class);
            }
            return (String) getProperty.invoke(null, name);
        } catch (ReflectiveOperationException e) {
            return "";
        }
    }
}
