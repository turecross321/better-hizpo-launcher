package dev.hizpo.recorder;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import com.nwd.can.sdk.outer.adil.ICanRemote4OuterFeature;
import com.nwd.can.sdk.outer.adil.ICanRemoteModelCallback;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Writes one tab separated file per session: ms since boot, wall clock, source, content.
 * Only listens. Nothing is ever written to the CAN box.
 */
public class RecorderService extends Service {
    private static final String TAG = "DriveRecorder";

    private static final String[] BROADCASTS = {
            "com.nwd.action.ACTION_KEY_VALUE",
            "com.nwd.action.SWITCH_HEADER",
            "com.nwd.android.ACTION_STATUSBAR_STRING",
            "com.android.action.ACTION_BACKCAR_STATE_CHANGE",
            "com.nwd.ACTION_ILL_STATE_CHANGE",
            "com.nwd.action.ACTION_HAND_BREAK_STATE_CHANGE",
            "com.nwd.action.ACTION_MCU_STATE_CHANGE",
    };
    private static final String[] SETTINGS = {
            "mcu_backcar_state", "mcu_hand_break", "high_beam_state", "mcu_system_volume"};

    // Read by MainActivity
    static volatile RecorderService running;
    volatile File file;
    volatile int frames, invalidFrames, fixes;
    volatile long lastFrameAt;
    volatile String status = "", gps = "no fix", error = "";
    final Map<Integer, Integer> frameTypes = new LinkedHashMap<>();
    final ArrayDeque<String> recent = new ArrayDeque<>();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FileOutputStream stream;
    private Writer writer;
    private volatile boolean stopped;
    private Process logcat;
    private ICanRemote4OuterFeature can;
    private boolean bound;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        startForeground(1, notification());
        file = new File(getExternalFilesDir(null),
                "drive-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".tsv");
        try {
            stream = new FileOutputStream(file);
            writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8);
        } catch (IOException e) {
            error = "Cannot write " + file + ": " + e.getMessage();
        }
        running = this;
        record("start", "recorder 0.1, READ_LOGS " + granted(Manifest.permission.READ_LOGS)
                + ", location " + granted(Manifest.permission.ACCESS_FINE_LOCATION));
        listenBroadcasts();
        listenSettings();
        listenGps();
        bindCan();
        new Thread(this::readLog, "logcat").start();
        handler.post(sync);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) { return START_STICKY; }

    @Override public void onDestroy() {
        record("stop", "frames " + frames + ", invalid " + invalidFrames);
        stopped = true;
        running = null;
        handler.removeCallbacksAndMessages(null);
        if (logcat != null) logcat.destroy();
        unregisterReceiver(receiver);
        getContentResolver().unregisterContentObserver(observer);
        getSystemService(LocationManager.class).removeUpdates(location);
        if (bound) unbindService(connection);
        synchronized (this) {
            flushToDisk();
            try { if (writer != null) writer.close(); } catch (IOException ignored) { }
            writer = null;
        }
        super.onDestroy();
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("rec", "Recording", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), 0);
        return new Notification.Builder(this, "rec")
                .setSmallIcon(android.R.drawable.ic_menu_save)
                .setContentTitle("Recording drive data")
                .setContentIntent(open)
                .build();
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    synchronized void record(String source, String content) {
        if (writer == null) return;
        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        try {
            writer.write(SystemClock.elapsedRealtime() + "\t" + time + "\t" + source + "\t"
                    + content.replace('\n', ' ').replace('\t', ' ') + "\n");
        } catch (IOException e) {
            error = "Write failed: " + e.getMessage();
        }
    }

    private void event(String source, String content) {
        record(source, content);
        synchronized (recent) {
            recent.addFirst(source + "  " + content);
            while (recent.size() > 8) recent.removeLast();
        }
    }

    // The car can cut power at any moment, so push to storage often
    private final Runnable sync = new Runnable() {
        @Override public void run() {
            flushToDisk();
            handler.postDelayed(this, 2000);
        }
    };

    private synchronized void flushToDisk() {
        if (writer == null) return;
        try {
            writer.flush();
            stream.getFD().sync();
        } catch (IOException e) {
            error = "Sync failed: " + e.getMessage();
        }
    }

    private void readLog() {
        while (!stopped) {
            try {
                logcat = new ProcessBuilder("logcat", "-v", "threadtime", "-T", "1",
                        "Can:D", "nwdapp_KernelService:D", "*:S").redirectErrorStream(true).start();
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(logcat.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while (!stopped && (line = in.readLine()) != null) onLogLine(line);
            } catch (IOException e) {
                Log.w(TAG, "logcat failed", e);
            }
            if (!stopped) {
                record("error", "logcat ended, restarting");
                SystemClock.sleep(1000);
            }
        }
    }

    private void onLogLine(String line) {
        String hex = Frames.fromLogLine(line);
        if (hex == null) {
            // Head unit microcontroller traffic, kept for later analysis
            int at = line.indexOf("nwdapp_KernelService");
            if (at >= 0) record("mcu", line.substring(at + "nwdapp_KernelService".length()));
            return;
        }
        record("frame", hex);
        byte[] f = Frames.parse(hex);
        if (!Frames.valid(f)) {
            invalidFrames++;
            return;
        }
        frames++;
        lastFrameAt = SystemClock.elapsedRealtime();
        synchronized (frameTypes) {
            frameTypes.merge(f[1] & 0xFF, 1, Integer::sum);
        }
        String text = Frames.describeStatus(f);
        if (text != null) {
            status = text;
        } else {
            synchronized (recent) {
                recent.addFirst("frame  " + hex);
                while (recent.size() > 8) recent.removeLast();
            }
        }
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            StringBuilder s = new StringBuilder(intent.getAction());
            Bundle extras = intent.getExtras();
            if (extras != null) {
                for (String key : extras.keySet()) {
                    Object v = extras.get(key);
                    s.append(' ').append(key).append('=')
                            .append(v instanceof byte[] ? Frames.hex((byte[]) v) : String.valueOf(v));
                }
            }
            event("broadcast", s.toString());
        }
    };

    private void listenBroadcasts() {
        IntentFilter filter = new IntentFilter();
        for (String action : BROADCASTS) filter.addAction(action);
        registerReceiver(receiver, filter);
    }

    private final ContentObserver observer = new ContentObserver(handler) {
        @Override public void onChange(boolean selfChange, Uri uri) {
            String name = uri.getLastPathSegment();
            if (Arrays.asList(SETTINGS).contains(name)) recordSetting(name);
        }
    };

    private void recordSetting(String name) {
        event("setting", name + "=" + Settings.System.getString(getContentResolver(), name));
    }

    private void listenSettings() {
        getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, observer);
        for (String name : SETTINGS) recordSetting(name);
    }

    private final LocationListener location = new LocationListener() {
        @Override public void onLocationChanged(Location l) {
            fixes++;
            gps = String.format(Locale.US, "%.0f km/h", l.getSpeed() * 3.6f);
            record("gps", String.format(Locale.US, "lat=%.6f lon=%.6f speed_ms=%.2f bearing=%.1f alt=%.1f acc=%.1f utc=%d",
                    l.getLatitude(), l.getLongitude(), l.getSpeed(), l.getBearing(),
                    l.getAltitude(), l.getAccuracy(), l.getTime()));
        }
        @Override public void onStatusChanged(String provider, int s, Bundle extras) { }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) { }
    };

    private void listenGps() {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return;
        try {
            getSystemService(LocationManager.class)
                    .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, location);
        } catch (IllegalArgumentException e) {
            record("error", "no GPS provider");
        }
    }

    private void bindCan() {
        Intent intent = new Intent("com.nwd.can.service.ACTION_CAN_SERVICE").setPackage("com.nwd.can.setting");
        bound = bindService(intent, connection, Context.BIND_AUTO_CREATE);
        record("binder", "bind " + bound);
    }

    private ICanRemoteModelCallback callback(String name) {
        return new ICanRemoteModelCallback.Stub() {
            @Override public void onDistributeCanData(byte[] packet) {
                event("binder", name + " " + Frames.hex(packet));
            }
        };
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            can = ICanRemote4OuterFeature.Stub.asInterface(binder);
            try {
                // The vendor's built-in third party credential
                can.initSdkCfg("nwdthirdapp", "d39df3d908cf7136227987e37d5b2c7d", (byte) 0, "");
                can.addDoorCallBack(callback("door"));
                can.addCarInfoCallBack(callback("carinfo"));
                can.addAirCallBack(callback("air"));
                can.addRadarCallBack(callback("radar"));
                can.addSWCAngleCallBack(callback("angle"));
                can.addCanDataCallBack(callback("candata"));
                record("binder", "callbacks registered");
            } catch (Exception e) {
                record("error", "binder: " + e);
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            record("binder", "disconnected");
        }
    };
}
