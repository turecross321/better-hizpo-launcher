package dev.hizpo.launcher;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Our own volume dial (VolumeView), drawn over whatever is on screen while the stock popup is
 * disabled (tools/launcher.sh default). All Settings.System, PackageManager, AppOps, and vendor
 * Binder IPC calls run strictly off the main UI thread so knob turns, stalk presses, and touch
 * drags animate at locked 60 fps.
 */
class VolumeOverlay {
    private static final ComponentName STOCK = new ComponentName("com.android.launcher", "com.launcher.FloatBar");
    private static final String SERVICE = "com.nwd.setting.service.SettingFeature";
    private static final String CALLBACK = "com.nwd.setting.service.AudioSettingCallback";
    private static final int SET_AUDIO = 6, GET_AUDIO = 7, SET_MUTE = 10, REGISTER_CALLBACK = 24;
    private static final int MEDIA = 14, CALL = 16; // 15, in between, is navigation guidance
    private static final int DEFAULT_LEVEL = 12, DEFAULT_MAX = 40;
    private static final String ACTION_MUTE_STATE_CHANGE = "com.nwd.action.ACTION_MUTE_STATE_CHANGE";
    private static final String EXTRA_MUTE_STATE = "extra_mute_state";
    private static final String KEY_MUTE_STATE = "mcu_mute_state";
    private static final String KEY_MAX_VOLUME = "mcu_max_volume";
    private static final String KEY_HIGH_BEAM = "high_beam_state";

    private static final int STAY = 1800; // ms after the last change before the dial begins its exit

    static final int WINDOW_SIZE = VolumeView.WINDOW_SIZE;
    static final int DISC_INSET = VolumeView.DISC_INSET;
    static final int DISC_SIZE = VolumeView.DISC_SIZE;
    static final int X_HOME = 104, X_OUTSIDE = 14;
    static final int Y_TOP = 14, Y_BELOW_TOP_BAR = 84, Y_HOME_BOTTOM = 434;

    private static VolumeOverlay instance;
    private static volatile Runnable onMuteChanged;

    private volatile int mediaLevel = -1;
    private volatile int savedLevel;
    private volatile int maxLevel = DEFAULT_MAX;
    private volatile boolean nightMode;
    private volatile boolean overlayAllowed = true;
    private volatile boolean stockDisabled = true;
    private volatile boolean hwMuted;
    private volatile long reMuteUntilMs;
    private volatile long lastPermRefreshMs;
    private volatile SharedPreferences homePrefs;

    // Expected vendor echoes for audio levels we transmitted ourselves (silent speed-volume steps,
    // knob-filter corrections, touch drags, and stalk steps) so async echoes never bounce the UI.
    private static final int ECHOES = 16;
    private static final long ECHO_MS = 2500L;
    private final int[] echoKind = new int[ECHOES];
    private final int[] echoLevel = new int[ECHOES];
    private final long[] echoAt = new long[ECHOES];

    // Coalesced outgoing vendor audio/mute command slot so rapid touch drags never flood Binder/MCU.
    private final Object cmdLock = new Object();
    private int pendingMute = -1;
    private int pendingAudioKind = -1;
    private int pendingAudioLevel = -1;
    private boolean cmdDrainQueued;

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService ipc = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT);
            r.run();
        }, "206VolIpc");
        t.setDaemon(true);
        return t;
    });
    private final VolumeKnobFilter knobFilter = new VolumeKnobFilter();
    private VolumeView view;
    private volatile IBinder service;
    private volatile long connected;
    private int kind = MEDIA;
    private boolean held;
    private boolean debug;
    private int targetPosX = X_HOME, targetPosY = Y_HOME_BOTTOM;
    private WindowManager.LayoutParams place;

    /**
     * Horizontal window anchor: clears the 88 px left RailView whenever the rail is visible on ANY
     * launcher tab (Home, Radio, Music, Video, Apps, Aux/CD, Settings), and tucks to 14 px when the
     * rail is off-screen or covered (Android Auto, third-party apps, Reverse camera, Cinema, modals).
     */
    static int targetX(boolean railShowing) {
        return railShowing ? X_HOME : X_OUTSIDE;
    }

    /** Convenience overload for parked car-stage vs non-stage top-left placement. */
    static int targetY(boolean parkedStage) {
        return targetY(parkedStage, false, false);
    }

    /**
     * Vertical window anchor across all 1024x600 screen states:
     * <ul>
     *   <li>{@code Y_HOME_BOTTOM (434)} on the parked Home/Settings car stage when bottom-left is free.</li>
     *   <li>{@code Y_BELOW_TOP_BAR (84)} when bottom-left is occupied (e.g. {@link SpeedHudView} while
     *       driving/navigating, or the AI pill) AND a top-left bar is present ({@code StageQuickBar} or
     *       {@code RouteTestUi.HudBar}), or on panels/modals with a top-left bar (Aux/CD, Offline Maps,
     *       AA Display Preview, Cinema).</li>
     *   <li>{@code Y_TOP (14)} everywhere else.</li>
     * </ul>
     */
    static int targetY(boolean stageShowing, boolean bottomLeftOccupied, boolean topLeftBarShowing) {
        if (stageShowing && !bottomLeftOccupied) {
            return Y_HOME_BOTTOM;
        }
        return topLeftBarShowing ? Y_BELOW_TOP_BAR : Y_TOP;
    }

    private static int currentTargetX() {
        return targetX(HomeActivity.railShowing());
    }

    private static int currentTargetY() {
        return targetY(
                HomeActivity.stageShowing(),
                HomeActivity.stageBottomLeftOccupied(),
                HomeActivity.topLeftBarShowing());
    }

    /** Once per process; safe to call again. Main thread only. */
    static void start(Context context) {
        StalkKeys.start(context);
        if (instance == null) instance = new VolumeOverlay(context.getApplicationContext());
    }

    /** Re-anchors the volume dial whenever launcher screen, overlays, quick bar, or driving HUD change. */
    static void follow() {
        VolumeOverlay o = instance;
        if (o == null) return;
        int tx = currentTargetX();
        int ty = currentTargetY();
        o.targetPosX = tx;
        o.targetPosY = ty;
        if (o.place == null) return;
        if (o.view == null || o.view.getParent() == null) {
            o.place.x = tx;
            o.place.y = ty;
            return;
        }
        if (o.place.x == tx && o.place.y == ty && !o.view.isReanchoring()) return;
        if (o.view.leaving() || o.held) return;
        o.view.reanchor(o::commitWindowPosition);
    }

    private void commitWindowPosition() {
        if (place == null) return;
        if (place.x == targetPosX && place.y == targetPosY) return;
        place.x = targetPosX;
        place.y = targetPosY;
        if (view != null && view.getParent() != null) {
            try {
                context.getSystemService(WindowManager.class).updateViewLayout(view, place);
            } catch (IllegalArgumentException ignored) {}
        }
    }

    /** Told whenever the media volume goes to or from 0, so that the play/pause button follows at once. */
    static void onMuteChanged(Runnable r) {
        onMuteChanged = r;
    }

    private static void muteChanged() {
        Runnable r = onMuteChanged;
        if (r != null) r.run();
    }

    /** The radio has no pause: it is muted (hardware mute or media volume 0) and given back its level. */
    static boolean muted() {
        VolumeOverlay o = instance;
        return o != null && (o.hwMuted || (o.savedLevel > 0 && o.mediaLevel == 0));
    }

    /**
     * Mutes the media volume via hardware mute (or restores it) with zero main-thread Binder I/O.
     * False only if the volume service cannot be reached.
     */
    static boolean toggleMute() {
        VolumeOverlay o = instance;
        if (o == null || o.service == null) return false;
        if (o.mediaLevel < 0 && !o.hwMuted) {
            o.ipc.execute(() -> {
                if (o.mediaLevel < 0) o.mediaLevel = o.query(MEDIA);
                if (o.mediaLevel >= 0 || o.hwMuted) o.handler.post(VolumeOverlay::toggleMute);
            });
            return true;
        }
        int max = o.maxLevel;
        boolean night = o.nightMode;
        o.reMuteUntilMs = 0L;
        if (o.hwMuted) {
            int level = Math.max(0, o.mediaLevel);
            o.hwMuted = false;
            o.knobFilter.reset(level);
            SpeedVolume.onUserVolumeChanged(level);
            o.enqueueAudioCommand(0, -1, -1);
            o.postMuteChanged();
            o.postShow(MEDIA, level, max, night);
            return true;
        }
        if (o.mediaLevel == 0) {
            int level = o.savedLevel > 0 ? Math.min(o.savedLevel, max) : Math.min(DEFAULT_LEVEL, max);
            o.mediaLevel = level;
            o.knobFilter.reset(level);
            SpeedVolume.onUserVolumeChanged(level);
            o.enqueueAudioCommand(-1, MEDIA, level);
            o.postMuteChanged();
            o.postShow(MEDIA, level, max, night);
            return true;
        }
        int level = o.mediaLevel;
        o.savedLevel = level;
        o.saveMutedFromAsync(level);
        o.hwMuted = true;
        o.knobFilter.onHardwareMuteChanged(true, SystemClock.elapsedRealtime(), level);
        SpeedVolume.onUserVolumeChanged(0);
        o.enqueueAudioCommand(1, -1, -1);
        o.postMuteChanged();
        o.postShow(MEDIA, 0, max, night);
        return true;
    }

    private void postMuteChanged() {
        if (Looper.myLooper() == Looper.getMainLooper()) muteChanged();
        else handler.post(VolumeOverlay::muteChanged);
    }

    private void postShow(int type, int value, int max, boolean night) {
        if (Looper.myLooper() == Looper.getMainLooper()) showOnUi(type, value, max, night);
        else handler.post(() -> showOnUi(type, value, max, night));
    }

    private void saveMutedFromAsync(int level) {
        SharedPreferences prefs = homePrefs;
        if (prefs != null) {
            prefs.edit().putInt("mutedFrom", level).apply();
        } else {
            ipc.execute(() -> {
                SharedPreferences p = ensurePrefs();
                p.edit().putInt("mutedFrom", level).apply();
            });
        }
    }

    private SharedPreferences ensurePrefs() {
        SharedPreferences p = homePrefs;
        if (p == null) {
            p = context.getSharedPreferences("home", Context.MODE_PRIVATE);
            homePrefs = p;
        }
        return p;
    }

    /** The media level now (0 = muted), or -1 while the vendor has not reported it yet. */
    static int currentMediaLevel() {
        VolumeOverlay o = instance;
        if (o == null) return -1;
        if (o.hwMuted) return 0;
        int cur = o.mediaLevel;
        if (cur < 0 && o.service != null) {
            o.ipc.execute(() -> {
                if (o.mediaLevel < 0) o.mediaLevel = o.query(MEDIA);
            });
            return -1;
        }
        return o.hwMuted ? 0 : cur;
    }

    /** The highest media level the unit has (cached in memory; zero main-thread Settings IPC). */
    static int maxMediaLevel(Context c) {
        VolumeOverlay o = instance;
        if (o != null) return o.maxLevel;
        return Settings.System.getInt(c.getContentResolver(), KEY_MAX_VOLUME, DEFAULT_MAX);
    }

    /** A finger is on the dial: the speed-compensated volume keeps its hands off. */
    static boolean held() {
        VolumeOverlay o = instance;
        return o != null && o.held;
    }

    /**
     * Sets the media volume silently off the main thread (speed-compensated volume steps) and
     * swallows the vendor's echo so the dial never pops up.
     */
    static boolean setMediaSilent(int level) {
        VolumeOverlay o = instance;
        if (o == null || o.service == null || o.hwMuted || level < 0) return false;
        o.mediaLevel = level;
        o.enqueueAudioCommand(-1, MEDIA, level);
        return true;
    }

    private void enqueueAudioCommand(int muteCmd, int audioKind, int audioLevel) {
        boolean shouldSchedule;
        synchronized (cmdLock) {
            if (muteCmd >= 0) pendingMute = muteCmd;
            if (audioKind >= 0 && audioLevel >= 0) {
                pendingAudioKind = audioKind;
                pendingAudioLevel = audioLevel;
            }
            shouldSchedule = !cmdDrainQueued;
            if (shouldSchedule) cmdDrainQueued = true;
        }
        if (shouldSchedule) ipc.execute(drainAudioCommands);
    }

    private final Runnable drainAudioCommands = () -> {
        maybeRefreshPermissionsOnIpc();
        while (true) {
            final int muteCmd, audioKind, audioLevel;
            synchronized (cmdLock) {
                muteCmd = pendingMute;
                audioKind = pendingAudioKind;
                audioLevel = pendingAudioLevel;
                pendingMute = -1;
                pendingAudioKind = -1;
                pendingAudioLevel = -1;
                if (muteCmd < 0 && audioKind < 0) {
                    cmdDrainQueued = false;
                    return;
                }
            }
            if (muteCmd == 0) {
                call(SET_MUTE, d -> d.writeInt(0));
            }
            if (audioKind >= 0 && audioLevel >= 0) {
                expectEcho(audioKind, audioLevel);
                call(SET_AUDIO, d -> {
                    d.writeInt(audioKind);
                    d.writeInt(audioLevel);
                });
            }
            if (muteCmd == 1) {
                call(SET_MUTE, d -> d.writeInt(1));
            }
        }
    };

    private synchronized void expectEcho(int type, int level) {
        long now = SystemClock.elapsedRealtime();
        int slot = 0;
        for (int i = 0; i < ECHOES; i++) {
            if (echoAt[i] == 0L || now - echoAt[i] > ECHO_MS) {
                slot = i;
                break;
            }
            if (echoAt[i] < echoAt[slot]) slot = i;
        }
        echoKind[slot] = type;
        echoLevel[slot] = level;
        echoAt[slot] = now;
    }

    /** True if this callback event is the vendor's echo of a SET_AUDIO level we sent ourselves. */
    private synchronized boolean isOurEcho(int type, int level) {
        long now = SystemClock.elapsedRealtime();
        for (int i = 0; i < ECHOES; i++) {
            if (echoAt[i] != 0L && now - echoAt[i] <= ECHO_MS
                    && echoKind[i] == type && echoLevel[i] == level) {
                echoAt[i] = 0L;
                return true;
            }
        }
        return false;
    }

    /** Queries the vendor's current level for {@code type} (14 media), or -1. Call on {@link #ipc}. */
    private int query(int type) {
        IBinder s = service;
        if (s == null) return -1;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            data.writeInt(type);
            s.transact(GET_AUDIO, data, reply, 0);
            reply.readException();
            int v = reply.readInt();
            return v < 0 ? -1 : v;
        } catch (RemoteException | RuntimeException e) {
            Log.w("206Home", "setting service getAudioParam failed", e);
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** One step up or down (steering-wheel stalk / volume button), with zero main-thread I/O. */
    static void step(int by) {
        VolumeOverlay o = instance;
        if (o == null) return;
        if (o.mediaLevel < 0) {
            o.ipc.execute(() -> {
                if (o.mediaLevel < 0) o.mediaLevel = o.query(MEDIA);
                if (o.mediaLevel >= 0) o.handler.post(() -> step(by));
            });
            return;
        }
        int max = o.maxLevel;
        int prev = o.mediaLevel;
        int level = Math.max(0, Math.min(max, prev + by));
        if (level == prev && !(level == 0 || level == max)) return;
        boolean same = level == prev; // pushing against an end stop: bounce the dial
        o.mediaLevel = level;
        boolean wasHwMuted = o.hwMuted;
        if (wasHwMuted) {
            o.hwMuted = false;
            o.reMuteUntilMs = 0L;
            o.postMuteChanged();
        }
        o.knobFilter.reset(level);
        SpeedVolume.onUserVolumeChanged(level);
        if (wasHwMuted || !same) {
            o.enqueueAudioCommand(wasHwMuted ? 0 : -1, !same ? MEDIA : -1, !same ? level : -1);
        }
        o.postShow(MEDIA, level, max, o.nightMode);
    }

    /** Debug builds only: shows the dial for a kind (14 media, 15 guide, 16 call) at a level. */
    static void debug(int kind, int value, int max, boolean night) {
        VolumeOverlay o = instance;
        if (o != null) {
            o.debug = true;
            o.showWindow(kind, value, max, night);
        }
    }

    private VolumeOverlay(Context context) {
        this.context = context;
        ipc.execute(this::initOffMainThread);
    }

    private void initOffMainThread() {
        SharedPreferences prefs = ensurePrefs();
        int storedSaved = prefs.getInt("mutedFrom", 0);
        if (savedLevel == 0 && storedSaved > 0) savedLevel = storedSaved;

        ContentResolver cr = context.getContentResolver();
        try {
            hwMuted = Settings.System.getInt(cr, KEY_MUTE_STATE, 0) == 1;
        } catch (RuntimeException ignored) {}
        refreshMaxLevelOnIpc();
        refreshNightModeOnIpc(false);
        refreshPermissionsOnIpc();

        try {
            context.registerReceiver(muteReceiver, new IntentFilter(ACTION_MUTE_STATE_CHANGE));
        } catch (Throwable t) {
            Log.w("206Home", "Failed to register mute receiver", t);
        }
        try {
            IntentFilter pkgFilter = new IntentFilter(Intent.ACTION_PACKAGE_CHANGED);
            pkgFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
            pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            pkgFilter.addDataScheme("package");
            context.registerReceiver(packageReceiver, pkgFilter);
        } catch (Throwable t) {
            Log.w("206Home", "Failed to register stock package receiver", t);
        }
        try {
            cr.registerContentObserver(Settings.System.getUriFor(KEY_MUTE_STATE), false, muteObserver);
            cr.registerContentObserver(Settings.System.getUriFor(KEY_MAX_VOLUME), false, maxObserver);
            cr.registerContentObserver(Settings.System.getUriFor(KEY_HIGH_BEAM), false, nightObserver);
        } catch (Throwable t) {
            Log.w("206Home", "Failed to register volume settings observers", t);
        }
        try {
            context.bindService(new Intent("com.nwd.setting.service.ACTION_SETTING_SERVICE")
                    .setPackage("com.nwd.setting.service"), connection, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            Log.w("206Home", "Failed to bind vendor setting service", t);
        }
    }

    private void refreshMaxLevelOnIpc() {
        try {
            int m = Settings.System.getInt(context.getContentResolver(), KEY_MAX_VOLUME, DEFAULT_MAX);
            if (m > 0) maxLevel = m;
        } catch (RuntimeException ignored) {}
    }

    private void refreshNightModeOnIpc(boolean notifyVisibleDial) {
        try {
            boolean nextNight = "1".equals(Settings.System.getString(context.getContentResolver(), KEY_HIGH_BEAM));
            if (nextNight != nightMode) {
                nightMode = nextNight;
                if (notifyVisibleDial) {
                    handler.post(() -> {
                        if (view != null && view.getParent() != null && !debug) {
                            view.setNight(nextNight);
                        }
                    });
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private void maybeRefreshPermissionsOnIpc() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastPermRefreshMs >= 5000L) {
            refreshPermissionsOnIpc();
        }
    }

    private void refreshPermissionsOnIpc() {
        lastPermRefreshMs = SystemClock.elapsedRealtime();
        try {
            overlayAllowed = Settings.canDrawOverlays(context);
        } catch (RuntimeException ignored) {}
        try {
            stockDisabled = context.getPackageManager().getComponentEnabledSetting(STOCK)
                    == PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        } catch (RuntimeException ignored) {}
    }

    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) {
            if (intent == null) return;
            Uri data = intent.getData();
            String pkg = data != null ? data.getSchemeSpecificPart() : null;
            if (pkg == null || STOCK.getPackageName().equals(pkg)) {
                ipc.execute(VolumeOverlay.this::refreshPermissionsOnIpc);
            }
        }
    };

    private final BroadcastReceiver muteReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) {
            if (intent == null || !ACTION_MUTE_STATE_CHANGE.equals(intent.getAction())) return;
            Bundle extras = intent.getExtras();
            Object raw = extras != null ? extras.get(EXTRA_MUTE_STATE) : null;
            final boolean nextMuted;
            if (raw instanceof Byte) {
                nextMuted = ((Byte) raw) != 0;
            } else if (raw instanceof Integer) {
                nextMuted = ((Integer) raw) != 0;
            } else if (raw instanceof Boolean) {
                nextMuted = (Boolean) raw;
            } else {
                return;
            }
            handleExternalMute(nextMuted);
        }
    };

    private final ContentObserver muteObserver = new ContentObserver(handler) {
        @Override public void onChange(boolean selfChange) {
            ipc.execute(() -> {
                try {
                    boolean nextMuted = Settings.System.getInt(context.getContentResolver(), KEY_MUTE_STATE, 0) == 1;
                    handler.post(() -> handleExternalMute(nextMuted));
                } catch (RuntimeException ignored) {}
            });
        }
    };

    private final ContentObserver maxObserver = new ContentObserver(handler) {
        @Override public void onChange(boolean selfChange) {
            ipc.execute(VolumeOverlay.this::refreshMaxLevelOnIpc);
        }
    };

    private final ContentObserver nightObserver = new ContentObserver(handler) {
        @Override public void onChange(boolean selfChange) {
            ipc.execute(() -> refreshNightModeOnIpc(true));
        }
    };

    private void handleExternalMute(boolean nextMuted) {
        long now = SystemClock.elapsedRealtime();
        if (nextMuted) {
            reMuteUntilMs = 0L;
        } else if (reMuteUntilMs > 0L && now < reMuteUntilMs) {
            return;
        }
        if (nextMuted == hwMuted) return;
        hwMuted = nextMuted;
        knobFilter.onHardwareMuteChanged(hwMuted, now, mediaLevel);
        muteChanged();
        showOnUi(MEDIA, hwMuted ? 0 : Math.max(0, mediaLevel), maxLevel, nightMode);
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = binder;
            connected = SystemClock.elapsedRealtime();
            ipc.execute(() -> {
                if (service != binder) return;
                refreshPermissionsOnIpc();
                refreshMaxLevelOnIpc();
                refreshNightModeOnIpc(false);
                call(REGISTER_CALLBACK, data -> data.writeStrongBinder(callback));
                if (mediaLevel < 0) mediaLevel = query(MEDIA);
                handler.post(VolumeOverlay::muteChanged);
            });
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    private final Binder callback = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(CALLBACK);
            if (code == 1) { // notifyAudioParam; 2 and 3 are sound settings we ignore
                int type = data.readInt(), value = data.readInt();
                boolean ours = isOurEcho(type, value);
                if (type == MEDIA && !ours) {
                    if (!held && HeadUnitSettings.knobStabilizer(context)) {
                        VolumeKnobFilter.Result res = knobFilter.onHardwareVolume(value, SystemClock.elapsedRealtime());
                        if (res.action == VolumeKnobFilter.Action.CORRECT) {
                            int target = res.targetLevel;
                            mediaLevel = target;
                            enqueueAudioCommand(-1, MEDIA, target);
                            handler.post(() -> showFromCallback(MEDIA, target, true));
                            if (reply != null) reply.writeNoException();
                            return true;
                        }
                        if (res.action == VolumeKnobFilter.Action.RE_MUTE) {
                            int preMute = res.targetLevel;
                            mediaLevel = preMute;
                            hwMuted = true;
                            reMuteUntilMs = SystemClock.elapsedRealtime() + 600L;
                            enqueueAudioCommand(1, MEDIA, preMute);
                            handler.post(() -> {
                                muteChanged();
                                showFromCallback(MEDIA, 0, true);
                            });
                            if (reply != null) reply.writeNoException();
                            return true;
                        }
                    } else {
                        knobFilter.reset(value);
                    }
                }
                boolean changed = true;
                boolean unmutedByTurn = false;
                if (type == MEDIA) {
                    boolean wasMuted = hwMuted || mediaLevel == 0;
                    changed = mediaLevel >= 0 && value != mediaLevel;
                    if (!ours) {
                        mediaLevel = value;
                        if (hwMuted && changed) {
                            hwMuted = false;
                            reMuteUntilMs = 0L;
                            unmutedByTurn = true;
                        }
                        boolean nowMuted = hwMuted || value == 0;
                        if (wasMuted != nowMuted || unmutedByTurn) handler.post(VolumeOverlay::muteChanged);
                        SpeedVolume.onUserVolumeChanged(value);
                    }
                }
                final boolean valueChanged = changed || unmutedByTurn;
                final int displayValue = (type == MEDIA && hwMuted) ? 0 : value;
                if (type >= MEDIA && type <= CALL && !ours) {
                    handler.post(() -> showFromCallback(type, displayValue, valueChanged));
                }
            }
            if (reply != null) reply.writeNoException();
            return true;
        }
    };

    private void call(int code, Consumer<Parcel> arguments) {
        IBinder s = service;
        if (s == null) return;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            arguments.accept(data);
            s.transact(code, data, reply, 0);
            reply.readException();
        } catch (RemoteException | RuntimeException e) {
            Log.w("206Home", "setting service call " + code + " failed", e);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void showFromCallback(int type, int value, boolean changed) {
        // Ignore the vendor's unchanged initial registration echo right after connect.
        if (!changed && SystemClock.elapsedRealtime() - connected < 1500L) return;
        showOnUi(type, value, maxLevel, nightMode);
    }

    private void showOnUi(int type, int value, int max, boolean night) {
        if (!overlayAllowed || !stockDisabled) {
            ipc.execute(this::maybeRefreshPermissionsOnIpc);
            return;
        }
        showWindow(type, value, max, night);
    }

    private void showWindow(int type, int value, int max, boolean night) {
        if (!overlayAllowed) {
            ipc.execute(this::maybeRefreshPermissionsOnIpc);
            return;
        }
        kind = type;
        handler.removeCallbacks(hide);
        handler.removeCallbacks(remove);
        if (view == null) {
            view = new VolumeView(context, new VolumeView.Listener() {
                @Override public void set(int level) {
                    if (debug) return;
                    if (kind == MEDIA) {
                        boolean wasMuted = hwMuted || mediaLevel == 0;
                        boolean wasHwMuted = hwMuted;
                        mediaLevel = level;
                        hwMuted = false;
                        reMuteUntilMs = 0L;
                        knobFilter.reset(level);
                        SpeedVolume.onUserVolumeChanged(level);
                        if (wasMuted != (level == 0)) muteChanged();
                        enqueueAudioCommand(wasHwMuted ? 0 : -1, MEDIA, level);
                    } else {
                        enqueueAudioCommand(-1, kind, level);
                    }
                    stay();
                }

                @Override public void hold(boolean down) {
                    held = down;
                    stay();
                    if (!down && view != null && view.getParent() != null && !view.leaving()
                            && place != null && (place.x != targetPosX || place.y != targetPosY)) {
                        view.reanchor(VolumeOverlay.this::commitWindowPosition);
                    }
                }

                @Override public void toggleMute() {
                    if (debug) return;
                    VolumeOverlay.toggleMute();
                }
            });
        }

        int tx = currentTargetX();
        int ty = currentTargetY();
        targetPosX = tx;
        targetPosY = ty;

        if (place == null) {
            place = new WindowManager.LayoutParams(
                    WINDOW_SIZE, WINDOW_SIZE, tx, ty,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            place.gravity = Gravity.TOP | Gravity.START;
        }

        if (view.getParent() == null) {
            place.x = tx;
            place.y = ty;
            try {
                context.getSystemService(WindowManager.class).addView(view, place);
            } catch (RuntimeException e) {
                Log.w("206Home", "volume overlay addView failed", e);
                overlayAllowed = false;
                ipc.execute(this::refreshPermissionsOnIpc);
                return;
            }
            view.show(value, max, type, night);
        } else {
            boolean posMismatch = place.x != tx || place.y != ty;
            if (posMismatch && !held && view.getAlpha() < 0.08f) {
                commitWindowPosition();
                posMismatch = false;
            }
            view.show(value, max, type, night);
            if (posMismatch && !held) {
                view.reanchor(this::commitWindowPosition);
            }
        }
        stay();
    }

    private void stay() {
        handler.removeCallbacks(hide);
        handler.removeCallbacks(remove);
        if (view != null && view.leaving() && view.getParent() != null) {
            view.appear(); // finger or new volume step arrived mid-exit
        }
        if (!held) handler.postDelayed(hide, debug ? 8000L : STAY);
    }

    private final Runnable remove = this::removeWindow;
    private final Runnable hide = this::hideWindow;

    private void removeWindow() {
        handler.removeCallbacks(hide);
        held = false;
        debug = false;
        if (view != null && view.getParent() != null) {
            try {
                context.getSystemService(WindowManager.class).removeView(view);
            } catch (IllegalArgumentException ignored) {}
        }
    }

    private void hideWindow() {
        if (view == null || view.getParent() == null) {
            removeWindow();
            return;
        }
        // Safety fallback in case display sleep cancels ViewPropertyAnimator without running endAction
        handler.removeCallbacks(remove);
        handler.postDelayed(remove, VolumeView.EXIT_MS + 180L);
        view.hide(remove);
    }
}
