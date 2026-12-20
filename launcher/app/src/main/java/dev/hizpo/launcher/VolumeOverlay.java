package dev.hizpo.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowManager;

import java.util.function.Consumer;

/**
 * Our own volume dial (VolumeView), drawn over whatever is on screen. It only appears while the
 * stock popup is switched off (tools/launcher.sh default). The volume itself belongs to the vendor's
 * setting service, spoken to here by hand: see dump/src, com.nwd.setting.service.SettingFeature.
 */
class VolumeOverlay {
    private static final ComponentName STOCK = new ComponentName("com.android.launcher", "com.launcher.FloatBar");
    private static final String SERVICE = "com.nwd.setting.service.SettingFeature";
    private static final String CALLBACK = "com.nwd.setting.service.AudioSettingCallback";
    private static final int SET_AUDIO = 6, REGISTER_CALLBACK = 24;
    private static final int MEDIA = 14, CALL = 16; // 15, in between, is navigation

    private static final int STAY = 1800; // ms after the last change, before it starts to leave

    private static VolumeOverlay instance;

    private static final int GET_AUDIO = 7, DEFAULT_LEVEL = 12;
    private static volatile Runnable onMuteChanged;

    private volatile int mediaLevel = -1; // the vendor reports the levels when we register, and on every change
    private volatile int savedLevel; // the level before the radio was muted (kept over restarts)

    // Our own silent steps (speed-compensated volume): the vendor echoes each one back, and the echo must not
    // pop up the dial or count as the driver turning the volume. Each is expected once, within a short while.
    private static final int ECHOES = 4;
    private static final long ECHO_MS = 2500;
    private final int[] echoLevel = new int[ECHOES];
    private final long[] echoAt = new long[ECHOES];

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService ipc = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "206VolIpc");
        t.setDaemon(true);
        return t;
    });
    private VolumeView view;
    private volatile IBinder service;
    private long connected;
    private int kind = MEDIA;
    private boolean held; // a finger is on it
    private boolean debug;
    private int targetPosX = X_HOME, targetPosY = Y_TOP;
    private WindowManager.LayoutParams place;
    private android.animation.ValueAnimator posAnim;
    static final int X_HOME = 104, X_OUTSIDE = 14;
    static final int Y_TOP = 14, Y_BELOW_QUICKBAR = 74;

    static int targetX(boolean dockShowing) {
        return dockShowing ? X_HOME : X_OUTSIDE;
    }

    static int targetY(boolean dockShowing, boolean quickBarShowing) {
        return (dockShowing && quickBarShowing) ? Y_BELOW_QUICKBAR : Y_TOP;
    }

    /** Once per process; safe to call again. Main thread only. */
    static void start(Context context) {
        StalkKeys.start(context);
        if (instance == null) instance = new VolumeOverlay(context.getApplicationContext());
    }

    /** Animates the volume dial between Home (top-left or below StageQuickBar) and top-left outside Home. */
    static void follow() {
        VolumeOverlay o = instance;
        if (o == null) return;
        boolean home = HomeActivity.dockShowing();
        boolean qb = HomeActivity.quickBarShowing();
        int tx = targetX(home);
        int ty = targetY(home, qb);
        if (tx == o.targetPosX && ty == o.targetPosY
                && (o.place == null
                || (o.posAnim != null && o.posAnim.isRunning())
                || (o.place.x == tx && o.place.y == ty))) {
            return;
        }
        o.targetPosX = tx;
        o.targetPosY = ty;
        o.moveTo(tx, ty, true);
    }

    private void moveTo(int tx, int ty, boolean animate) {
        if (place == null) return;
        if (posAnim != null) {
            posAnim.cancel();
            posAnim = null;
        }
        if (animate && view != null && view.getParent() != null) {
            final int startX = place.x, startY = place.y;
            if (startX == tx && startY == ty) return;
            WindowManager wm = context.getSystemService(WindowManager.class);
            posAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
            posAnim.setDuration(260L);
            posAnim.setInterpolator(Ui.OUT);
            posAnim.addUpdateListener(a -> {
                if (view == null || view.getParent() == null || place == null) return;
                float t = (float) a.getAnimatedValue();
                int nx = Math.round(startX + (tx - startX) * t);
                int ny = Math.round(startY + (ty - startY) * t);
                if (nx == place.x && ny == place.y) return;
                place.x = nx;
                place.y = ny;
                try {
                    wm.updateViewLayout(view, place);
                } catch (IllegalArgumentException ignored) {}
            });
            posAnim.start();
        } else {
            place.x = tx;
            place.y = ty;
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

    /** The radio has no pause: it is muted (media volume 0) and given back its level. */
    static boolean muted() {
        VolumeOverlay o = instance;
        return o != null && o.savedLevel > 0 && o.mediaLevel == 0;
    }

    /**
     * Mutes the media volume, or restores it. The level is asked for if the vendor has not told it yet.
     * False only if the volume service cannot be reached (then nothing is changed).
     */
    static boolean toggleMute() {
        VolumeOverlay o = instance;
        if (o == null) return false;
        if (o.mediaLevel < 0) o.mediaLevel = o.query(MEDIA);
        if (o.mediaLevel < 0) return false;
        int max = Settings.System.getInt(o.context.getContentResolver(), "mcu_max_volume", 40);
        int level;
        if (o.mediaLevel == 0) { // muted by us, or turned right down: back to what it was, or a fair level
            level = o.savedLevel > 0 ? o.savedLevel : Math.min(DEFAULT_LEVEL, max);
        } else {
            o.savedLevel = o.mediaLevel;
            o.context.getSharedPreferences("home", Context.MODE_PRIVATE).edit().putInt("mutedFrom", o.savedLevel).apply();
            level = 0;
        }
        o.mediaLevel = level; // the callback confirms it
        SpeedVolume.onUserVolumeChanged(level);
        o.call(SET_AUDIO, data -> {
            data.writeInt(MEDIA);
            data.writeInt(level);
        });
        boolean night = "1".equals(Settings.System.getString(o.context.getContentResolver(), "high_beam_state"));
        o.show(MEDIA, level, max, night);
        return true;
    }

    /** The media level now (0 = muted), or -1 while the vendor has not told it and it cannot be asked. */
    static int currentMediaLevel() {
        VolumeOverlay o = instance;
        if (o == null) return -1;
        if (o.mediaLevel < 0) o.mediaLevel = o.query(MEDIA);
        return o.mediaLevel;
    }

    /** The highest media level the unit has. */
    static int maxMediaLevel(Context c) {
        return Settings.System.getInt(c.getContentResolver(), "mcu_max_volume", 40);
    }

    /** A finger is on the dial: the speed-compensated volume keeps its hands off. */
    static boolean held() {
        VolumeOverlay o = instance;
        return o != null && o.held;
    }

    /**
     * Sets the media volume without showing the dial (the speed-compensated volume's steps). The vendor's echo
     * of this very change is swallowed too. False if the volume service cannot be reached.
     */
    static boolean setMediaSilent(int level) {
        VolumeOverlay o = instance;
        if (o == null || o.service == null || level < 0) return false;
        o.expectEcho(level);
        o.mediaLevel = level;
        o.call(SET_AUDIO, data -> {
            data.writeInt(MEDIA);
            data.writeInt(level);
        });
        return true;
    }

    private synchronized void expectEcho(int level) {
        long now = SystemClock.elapsedRealtime();
        int slot = 0;
        for (int i = 0; i < ECHOES; i++) { // a free or expired slot, else the oldest
            if (echoAt[i] == 0 || now - echoAt[i] > ECHO_MS) {
                slot = i;
                break;
            }
            if (echoAt[i] < echoAt[slot]) slot = i;
        }
        echoLevel[slot] = level;
        echoAt[slot] = now;
    }

    /** Whether this media level is the echo of one of our silent steps (and then forgets it). */
    private synchronized boolean isOurEcho(int level) {
        long now = SystemClock.elapsedRealtime();
        for (int i = 0; i < ECHOES; i++) {
            if (echoAt[i] != 0 && now - echoAt[i] <= ECHO_MS && echoLevel[i] == level) {
                echoAt[i] = 0;
                return true;
            }
        }
        return false;
    }

    /** The vendor's current level for a kind (14 media), or -1. */
    private int query(int type) {
        if (service == null) return -1;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            data.writeInt(type);
            service.transact(GET_AUDIO, data, reply, 0);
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

    /** One step up or down, as the volume buttons did. Queries the service first if the initial level has not arrived yet. */
    static void step(int by) {
        VolumeOverlay o = instance;
        if (o == null) return;
        if (o.mediaLevel < 0) o.mediaLevel = o.query(MEDIA);
        if (o.mediaLevel < 0) return;
        int max = Settings.System.getInt(o.context.getContentResolver(), "mcu_max_volume", 40);
        int level = Math.max(0, Math.min(max, o.mediaLevel + by));
        if (level == o.mediaLevel && !(level == 0 || level == max)) return;
        boolean same = level == o.mediaLevel; // pushing against an end stop: the dial bounces
        o.mediaLevel = level;
        SpeedVolume.onUserVolumeChanged(level);
        if (!same) {
            o.call(SET_AUDIO, data -> {
                data.writeInt(MEDIA);
                data.writeInt(level);
            });
        }
        o.show(MEDIA, level, max, "1".equals(Settings.System.getString(o.context.getContentResolver(), "high_beam_state")));
    }

    /** Debug builds only: shows the dial for a kind (14 media, 15 guide, 16 call) at a level. */
    static void debug(int kind, int value, int max, boolean night) {
        if (instance != null) {
            instance.debug = true;
            instance.show(kind, value, max, night);
        }
    }

    private VolumeOverlay(Context context) {
        this.context = context; // the view is made when the first change comes
        savedLevel = context.getSharedPreferences("home", Context.MODE_PRIVATE).getInt("mutedFrom", 0);
        context.bindService(new Intent("com.nwd.setting.service.ACTION_SETTING_SERVICE")
                .setPackage("com.nwd.setting.service"), connection, Context.BIND_AUTO_CREATE);
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = binder;
            connected = SystemClock.elapsedRealtime();
            ipc.execute(() -> {
                if (service != binder) return;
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
                boolean changed = true;
                boolean ours = type == MEDIA && isOurEcho(value); // our own silent step coming back
                if (type == MEDIA) {
                    boolean was = mediaLevel == 0;
                    changed = mediaLevel >= 0 && value != mediaLevel;
                    mediaLevel = value;
                    if (was != (value == 0)) handler.post(VolumeOverlay::muteChanged);
                    if (!ours) SpeedVolume.onUserVolumeChanged(value); // anything but us moved it: that is the new truth
                }
                final boolean valueChanged = changed;
                if (type >= MEDIA && type <= CALL && !ours) handler.post(() -> show(type, value, valueChanged));
            }
            if (reply != null) reply.writeNoException();
            return true;
        }
    };

    private void call(int code, Consumer<Parcel> arguments) {
        if (service == null) return;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            arguments.accept(data);
            service.transact(code, data, reply, 0);
            reply.readException();
        } catch (RemoteException | RuntimeException e) {
            Log.w("206Home", "setting service call " + code + " failed", e);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void show(int type, int value, boolean changed) {
        // On registration the vendor may echo the unchanged current level: ignore that echo, but never eat real changes.
        if (!changed && SystemClock.elapsedRealtime() - connected < 1500) return;
        if (!Settings.canDrawOverlays(context) || context.getPackageManager().getComponentEnabledSetting(STOCK)
                != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) return;
        int max = Settings.System.getInt(context.getContentResolver(), "mcu_max_volume", 40);
        boolean night = "1".equals(Settings.System.getString(context.getContentResolver(), "high_beam_state"));
        show(type, value, max, night);
    }

    private void show(int type, int value, int max, boolean night) {
        if (!Settings.canDrawOverlays(context)) return;
        kind = type;
        handler.removeCallbacks(remove);
        if (view == null) {
            view = new VolumeView(context, new VolumeView.Listener() {
                @Override public void set(int level) {
                    if (debug) return;
                    if (kind == MEDIA) SpeedVolume.onUserVolumeChanged(level);
                    call(SET_AUDIO, data -> {
                        data.writeInt(kind);
                        data.writeInt(level);
                    });
                    stay();
                }

                @Override public void hold(boolean down) {
                    held = down;
                    stay();
                }
            });
        }
        boolean home = HomeActivity.dockShowing();
        boolean qb = HomeActivity.quickBarShowing();
        int tx = targetX(home);
        int ty = targetY(home, qb);
        boolean sameTarget = (tx == targetPosX && ty == targetPosY);
        targetPosX = tx;
        targetPosY = ty;
        if (place == null) {
            place = new WindowManager.LayoutParams(152, 152, tx, ty,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            place.gravity = Gravity.TOP | Gravity.START;
        }
        if (view.getParent() == null) {
            if (posAnim != null) {
                posAnim.cancel();
                posAnim = null;
            }
            place.x = tx;
            place.y = ty;
            context.getSystemService(WindowManager.class).addView(view, place);
        } else if ((place.x != tx || place.y != ty)
                && !(sameTarget && posAnim != null && posAnim.isRunning())) {
            moveTo(tx, ty, true);
        }
        view.show(value, max, type, night);
        stay();
    }

    private void stay() {
        handler.removeCallbacks(hide);
        handler.removeCallbacks(remove);
        if (view != null && view.leaving() && view.getParent() != null) view.appear(); // a finger came back mid-exit
        if (!held) handler.postDelayed(hide, debug ? 8000 : STAY);
    }

    private final Runnable remove = () -> {
        if (posAnim != null) {
            posAnim.cancel();
            posAnim = null;
        }
        if (view != null && view.getParent() != null) VolumeOverlay.this.context.getSystemService(WindowManager.class).removeView(view);
    };

    private final Runnable hide = () -> {
        if (view != null) view.hide();
        handler.postDelayed(remove, VolumeView.EXIT_MS + 40); // after it has gone
    };
}
