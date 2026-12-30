package dev.hizpo.launcher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Everything the car tells us, as (type, value) strings:
 * frame (CAN box status frame, hex), lights, reverse (0/1), speed (km/h from GPS),
 * heading (degrees from north, from GPS while moving), media (see NowPlaying),
 * aa (the phone link Android Auto has up: "auto_wireless" once up, "connecting" while negotiating, else empty),
 * bt (hands-free Bluetooth state from key_bt_state: 0 idle, 1 connecting, 2+ connected),
 * wifi (0 off, else signal strength 1-4), phone (its name, or empty if unknown).
 * Listens only. See docs/can-api.md.
 */
class CarSource {
    interface Sink { void send(String type, String value); }
    interface SpeedListener {
        void onSpeed(boolean valid, int displayKmh, float speedMps, float gradePercent, GpsSpeedEstimator.Source source);
    }

    private static final Pattern STATUS_FRAME =
            Pattern.compile("DataHandler\\.java--distribution--\\d+------(2E01[0-9A-F]+)\\s*$");

    private final Context context;
    private final Sink sink;
    private final Map<String, String> latest = new LinkedHashMap<>();
    private volatile boolean stopped;
    private boolean gpsStarted;
    private volatile boolean visible = true;
    private String customState = "";
    private String customPhone = "";
    private int lastAaUi = -1;
    void setVisible(boolean value) {
        visible = value;
        if (value) handler.post(pollLink); // bring the screen up to date now, not at the next poll
    }
    private volatile Process logcat;
    private volatile java.util.function.Consumer<Location> locationListener;
    private volatile SpeedListener speedListener;
    private final Object speedLock = new Object();
    private final GpsSpeedEstimator speedEstimator = new GpsSpeedEstimator();
    private final GpsSpeedEstimator.Fix speedFix = new GpsSpeedEstimator.Fix();
    private volatile boolean hadGpsFix;
    private volatile boolean lastSpeedValid;
    private volatile float lastFilteredSpeedMps;
    private volatile float lastFilteredSpeedKmh;

    void setLocationListener(java.util.function.Consumer<Location> listener) {
        this.locationListener = listener;
    }

    void setSpeedListener(SpeedListener listener) {
        this.speedListener = listener;
    }

    boolean hasSpeedFix() {
        return hadGpsFix;
    }

    /** Latest Kalman/stationary-filtered ground speed in m/s (0 while stopped or before first live fix). */
    float filteredSpeedMps() {
        return hadGpsFix && lastSpeedValid ? lastFilteredSpeedMps : 0f;
    }

    /** True only when moving fast enough with acceptable position & bearing accuracy for GPS course to be real. */
    boolean isBearingTrusted(Location l) {
        return hadGpsFix && lastSpeedValid && lastFilteredSpeedKmh >= 6.5f && l != null && l.hasBearing()
                && (!l.hasAccuracy() || l.getAccuracy() <= 20f)
                && (!l.hasBearingAccuracy() || l.getBearingAccuracyDegrees() <= 35f);
    }

    private final NowPlaying nowPlaying;

    CarSource(Context context, Sink sink) {
        this.context = context;
        this.nowPlaying = new NowPlaying(context, this::publishMedia);
        this.sink = sink;
    }

    void setLocalMedia(LocalMedia localMedia) {
        nowPlaying.setLocalMedia(localMedia);
    }

    /** The radio is read through its one connection, the controller's. */
    void setRadio(RadioController radio) {
        nowPlaying.setRadio(radio);
        radio.setOnTuned(this::publishMedia);
    }

    void setAaMedia(NavFeed.AaMedia media) {
        nowPlaying.setAaMedia(media);
    }

    void refreshMedia() {
        publishMedia();
    }

    private void publishMedia() {
        if (stopped || !handler.getLooper().getThread().isAlive()) return;
        handler.post(() -> {
            if (!stopped) publish("media", nowPlaying.read());
        });
    }

    private final Handler mainHandler = new Handler(android.os.Looper.getMainLooper());
    private volatile boolean receiversRegistered;

    void start() {
        handler.post(() -> {
            if (stopped) return;
            IntentFilter filter = new IntentFilter();
            filter.addAction("com.android.action.ACTION_BACKCAR_STATE_CHANGE");
            filter.addAction("com.nwd.ACTION_ILL_STATE_CHANGE");
            filter.addAction("com.bt.ACTION_AVRCP_MUSIC_ID3");
            filter.addAction("com.bt.ACTION_AVRCP_RELEASE");
            filter.addAction("com.nwd.action.send_media_play_info");
            filter.addAction("com.nwd.action.ACTION_CHANGE_SOURCE");
            filter.addAction("com.nwd.radio.service.ACTION_RADIO_STATE");
            filter.addAction(AndroidAuto.ACTION_STATE);
            context.registerReceiver(receiver, filter, null, handler);
            try {
                context.getContentResolver().registerContentObserver(
                        Settings.System.getUriFor("key_bt_state"), false, btObserver);
                context.getContentResolver().registerContentObserver(
                        Settings.System.getUriFor("bt_phone_name"), false, btObserver);
                context.getContentResolver().registerContentObserver(
                        Settings.System.getUriFor("mcu_current_source"), false, radioSourceObserver);
                context.getContentResolver().registerContentObserver(
                        Settings.System.getUriFor("nwd_radio_state"), false, radioSourceObserver);
                context.getContentResolver().registerContentObserver(
                        Settings.System.getUriFor("high_beam_state"), false, lightsObserver);
            } catch (RuntimeException ignored) {}
            receiversRegistered = true;
            if (stopped) return;
            // Broadcasts only report changes, so read where things stand now
            publish("lights", setting("high_beam_state"));
            publish("reverse", setting("mcu_backcar_state"));
            publishBtAndPhone();
            AndroidAuto.queryState(context);
            startGps();
            handler.post(pollLink);
        });
        new Thread(this::readLog, "logcat").start();
    }

    void stop() {
        stopped = true;
        handler.removeCallbacksAndMessages(null);
        pollThread.quitSafely();
        if (logcat != null) logcat.destroy();
        if (receiversRegistered) {
            try { context.unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) {}
            try { context.getContentResolver().unregisterContentObserver(btObserver); } catch (RuntimeException ignored) {}
            try { context.getContentResolver().unregisterContentObserver(radioSourceObserver); } catch (RuntimeException ignored) {}
            try { context.getContentResolver().unregisterContentObserver(lightsObserver); } catch (RuntimeException ignored) {}
        }
        try { context.getSystemService(LocationManager.class).removeUpdates(location); } catch (RuntimeException ignored) {}
    }

    void refreshLink() {
        AndroidAuto.queryState(context);
        handler.post(pollLink);
    }

    void applyAaState(String st, String stage, String err, String btName, String ph, int ui) {
        if (stopped || !handler.getLooper().getThread().isAlive()) return;
        handler.post(() -> {
            if (!stopped) applyAaStateOnHandler(st, stage, err, btName, ph, ui);
        });
    }

    private void applyAaStateOnHandler(String st, String stage, String err, String btName, String ph, int ui) {
        customState = st != null ? st : "";
        customPhone = ph != null ? ph : "";
        if (btName != null && !btName.isEmpty()) AndroidAuto.localBtName = btName;
        boolean linked = !customState.isEmpty() && !customState.equals(AndroidAuto.CONNECTING);
        AndroidAuto.setConnected(linked);
        publish("aa_stage", stage != null ? stage : "idle");
        publish("aa_error", err != null ? err : "");
        publish("aa", customState);
        if (ui >= 0) {
            int normalizedUi = ui == 1 ? 1 : 0;
            if (normalizedUi != lastAaUi) {
                lastAaUi = normalizedUi;
                sink.send("aa_ui", normalizedUi == 1 ? "1" : "0");
            }
        }
        publishBtAndPhone();
        publish("media", nowPlaying.read());
    }

    /** "toggle", "next" or "previous" for whatever is playing. */
    void control(String action) {
        handler.post(() -> nowPlaying.control(action));
        handler.postDelayed(() -> publish("media", nowPlaying.read()), 300); // show the change promptly
    }

    /** Moves the playhead of what is playing to ms. */
    void seek(long ms) {
        handler.post(() -> nowPlaying.seek(ms));
        handler.postDelayed(() -> publish("media", nowPlaying.read()), 300);
    }

    /** Sends the current state again, for a freshly loaded page. */
    synchronized void replay() {
        latest.forEach(sink::send);
    }

    private synchronized void publish(String type, String value) {
        if (value.equals(latest.put(type, value))) return;
        sink.send(type, value);
    }

    private String setting(String name) {
        String value = Settings.System.getString(context.getContentResolver(), name);
        return "1".equals(value) ? "1" : "0";
    }

    // Everything polled (media sessions, network, settings are all calls into other processes) happens
    // here, so that the main thread has only the page and the car to look after
    private final HandlerThread pollThread = startThread();
    private final Handler handler = new Handler(pollThread.getLooper());
    private final android.database.ContentObserver btObserver = new android.database.ContentObserver(handler) {
        @Override public void onChange(boolean selfChange) {
            publishBtAndPhone();
        }
    };
    private final android.database.ContentObserver radioSourceObserver = new android.database.ContentObserver(handler) {
        @Override public void onChange(boolean selfChange) {
            publishMedia();
        }
    };
    private final android.database.ContentObserver lightsObserver = new android.database.ContentObserver(handler) {
        @Override public void onChange(boolean selfChange) {
            publish("lights", setting("high_beam_state"));
        }
    };

    private static HandlerThread startThread() {
        HandlerThread thread = new HandlerThread("206Poll", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        thread.start();
        return thread;
    }

    private void publishBtAndPhone() {
        int bt = Settings.System.getInt(context.getContentResolver(), "key_bt_state", 0);
        publish("bt", String.valueOf(bt));
        boolean linked = !customState.isEmpty() && !customState.equals(AndroidAuto.CONNECTING);
        String name = !customPhone.isEmpty() ? customPhone : (bt >= 2 || linked ? phoneName() : "");
        publish("phone", name != null ? name : "");
    }

    private final Runnable pollLink = new Runnable() {
        @Override public void run() {
            publishBtAndPhone();
            if (visible) {
                publish("media", nowPlaying.read());
                publish("wifi", String.valueOf(DeviceControl.wifiStrength(context)));
                publish("adb", adbEnabled() ? "1" : "0");
            }
            handler.removeCallbacks(this);
            if (!stopped) handler.postDelayed(this, visible ? 2000 : 6000); // nobody is looking behind another app
        }
    };

    /** Whether USB/wireless ADB debugging is genuinely active (matches Settings strictly). */
    private boolean adbEnabled() {
        return DeviceControl.isAdbEnabled(context);
    }

    /** From the Bluetooth app if the phone is also paired and connected, else from the USB cable. */
    private String phoneName() {
        ContentResolver settings = context.getContentResolver();
        // Hands free state 2 and up means connected. Names with a colon are not phone names.
        String name = Settings.System.getString(settings, "bt_phone_name");
        if (Settings.System.getInt(settings, "key_bt_state", 0) >= 2 && name != null && !name.contains(":")) return name;
        // Android accessory product names identify the accessory, not necessarily the phone.
        return "";
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if ("com.nwd.action.send_media_play_info".equals(intent.getAction())) {
                nowPlaying.vendor(intent);
                publish("media", nowPlaying.read());
            } else if ("com.nwd.action.ACTION_CHANGE_SOURCE".equals(intent.getAction())) {
                publish("media", nowPlaying.read());
                handler.postDelayed(CarSource.this::publishMedia, 600);
            } else if ("com.nwd.radio.service.ACTION_RADIO_STATE".equals(intent.getAction())) {
                publish("media", nowPlaying.read());
            } else if ("com.bt.ACTION_AVRCP_MUSIC_ID3".equals(intent.getAction())) {
                nowPlaying.bluetooth(intent.getStringExtra("extra_avrcp_id3_title"),
                        intent.getStringExtra("extra_avrcp_id3_artist"));
            } else if ("com.bt.ACTION_AVRCP_RELEASE".equals(intent.getAction())) {
                nowPlaying.bluetooth("", "");
            } else if (AndroidAuto.ACTION_STATE.equals(intent.getAction())) {
                applyAaStateOnHandler(
                        intent.getStringExtra("state"),
                        intent.getStringExtra("stage"),
                        intent.getStringExtra("error"),
                        intent.getStringExtra("localBtName"),
                        intent.getStringExtra("phoneName"),
                        intent.getIntExtra("uiVisible", -1));
            } else if ("com.nwd.ACTION_ILL_STATE_CHANGE".equals(intent.getAction())) {
                publish("lights", flag(intent, "extra_ill_state"));
            } else {
                publish("reverse", flag(intent, "extra_back_state"));
            }
        }

        private String flag(Intent intent, String key) {
            Bundle extras = intent.getExtras();
            return extras != null && "1".equals(String.valueOf(extras.get(key))) ? "1" : "0";
        }
    };

    synchronized void startGps() {
        if (stopped || gpsStarted || context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) return;
        try {
            LocationManager lm = context.getSystemService(LocationManager.class);
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last != null) {
                mainHandler.post(() -> {
                    java.util.function.Consumer<Location> ll = locationListener;
                    if (!stopped && ll != null) ll.accept(last);
                });
            }
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, location, android.os.Looper.getMainLooper());
            gpsStarted = true;
        } catch (IllegalArgumentException e) {
            Log.w("206Home", "no GPS provider", e);
        }
    }

    void checkSpeedStaleness(long nowElapsedMs) {
        if (!hadGpsFix) return;
        final boolean valid;
        final int displayKmh;
        final float speedMps;
        final float gradePercent;
        final GpsSpeedEstimator.Source src;
        synchronized (speedLock) {
            GpsSpeedEstimator.Estimate est = speedEstimator.estimateAt(nowElapsedMs);
            valid = est.valid;
            displayKmh = est.displayKmh;
            speedMps = est.speedMps;
            gradePercent = est.gradePercent;
            src = est.source;
        }
        lastSpeedValid = valid;
        lastFilteredSpeedMps = valid ? speedMps : 0f;
        lastFilteredSpeedKmh = valid ? speedMps * 3.6f : 0f;
        publish("speed", String.valueOf(valid ? displayKmh : 0));
        SpeedListener sl = speedListener;
        if (sl != null) sl.onSpeed(valid, displayKmh, speedMps, gradePercent, src);
    }

    private final LocationListener location = new LocationListener() {
        @Override public void onLocationChanged(Location l) {
            long nanos = l.getElapsedRealtimeNanos();
            long elapsedMs = nanos > 0L ? nanos / 1_000_000L : SystemClock.elapsedRealtime();
            boolean hasAlt = l.hasAltitude();
            boolean hasHAcc = l.hasAccuracy();
            boolean hasVAcc = l.hasVerticalAccuracy();
            boolean hasSpd = l.hasSpeed();
            boolean hasSAcc = l.hasSpeedAccuracy();
            final boolean valid;
            final int displayKmh;
            final float speedMps;
            final float speedKmh;
            final float gradePercent;
            final GpsSpeedEstimator.Source src;
            synchronized (speedLock) {
                speedFix.set(
                        elapsedMs,
                        l.getLatitude(),
                        l.getLongitude(),
                        hasAlt, hasAlt ? l.getAltitude() : 0.0,
                        hasHAcc, hasHAcc ? l.getAccuracy() : 0f,
                        hasVAcc, hasVAcc ? l.getVerticalAccuracyMeters() : 0f,
                        hasSpd, hasSpd ? l.getSpeed() : 0f,
                        hasSAcc, hasSAcc ? l.getSpeedAccuracyMetersPerSecond() : 0f);
                GpsSpeedEstimator.Estimate est = speedEstimator.onFix(speedFix);
                valid = est.valid;
                displayKmh = est.displayKmh;
                speedMps = est.speedMps;
                speedKmh = est.speedKmh;
                gradePercent = est.gradePercent;
                src = est.source;
                hadGpsFix = true;
            }
            lastSpeedValid = valid;
            lastFilteredSpeedMps = valid ? speedMps : 0f;
            lastFilteredSpeedKmh = valid ? speedKmh : 0f;
            java.util.function.Consumer<Location> ll = locationListener;
            if (ll != null) ll.accept(l);
            publish("speed", String.valueOf(valid ? displayKmh : 0));
            SpeedListener sl = speedListener;
            if (sl != null) sl.onSpeed(valid, displayKmh, speedMps, gradePercent, src);
        }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) { }
    };

    private void readLog() {
        while (!stopped) {
            try {
                logcat = new ProcessBuilder("logcat", "-v", "brief", "-T", "1", "Can:D", "*:S").start();
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(logcat.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while (!stopped && (line = in.readLine()) != null) {
                    if (!line.contains("DataHandler.java--distribution--")) continue;
                    Matcher m = STATUS_FRAME.matcher(line);
                    if (m.find()) publish("frame", m.group(1));
                }
            } catch (IOException e) {
                Log.w("206Home", "logcat failed", e);
            }
            if (!stopped) SystemClock.sleep(1000);
        }
    }
}
