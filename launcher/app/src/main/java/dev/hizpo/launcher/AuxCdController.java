package dev.hizpo.launcher;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Controls external MCU media sources: AUX (line audio + optional CVBS video) and CD/DVD disc.
 * Reads hardware capability bits from {@code Settings.System} and installed vendor packages,
 * switches MCU audio ownership via {@code ACTION_REQUEST_CHANGE_SOURCE} and
 * {@code ACTION_MEDIA_PLAY}, and dispatches vendor MCU disc transport keys.
 */
public class AuxCdController {
    public static final int SOURCE_ID_AUX = 7;
    public static final int APP_ID_AUX = 9;
    public static final String PKG_AUX = "com.nwd.auxin";
    public static final String ACTIVITY_AUX = "com.nwd.auxin.home_horizontalActivity";

    public static final int SOURCE_ID_DVD = 1;
    public static final int APP_ID_DVD = 5;
    public static final String PKG_DVD = "com.nwd.dvd";
    public static final String ACTIVITY_DVD = "com.nwd.dvd.home_horizontalActivity";

    public static final int FEATURE_AUX = 4096;
    public static final int FEATURE_DVD = 4;
    public static final int DEVICE_DISK = 128;
    public static final int VIDEO_SIGNAL_AUX = 1;

    public static final String ACTION_REQUEST_CHANGE_SOURCE = "com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE";
    public static final String ACTION_CHANGE_SOURCE = "com.nwd.action.ACTION_CHANGE_SOURCE";
    public static final String ACTION_MEDIA_PLAY = "com.nwd.ACTION_MEDIA_PLAY";
    public static final String ACTION_KEY_VALUE = "com.nwd.action.ACTION_KEY_VALUE";
    public static final String ACTION_AUX_STATE_CHANGE = "com.nwd.action.ACTION_AUX_STATE_CHANGE";
    public static final String ACTION_DEVICE_CHANGE = "com.nwd.action.ACTION_DEVICE_CHANGE";

    public static final String EXTRA_SOURCE_ID = "extra_source_id";
    public static final String EXTRA_APP_ID = "extra_app_id";
    public static final String EXTRA_KEY_VALUE = "extra_key_value";

    public static final byte KEY_NEXT = 5;
    public static final byte KEY_PREVIOUS = 6;
    public static final byte KEY_PLAY_PAUSE = 7;
    public static final byte KEY_EJECT = 12;

    static final String KEY_FACTORY_FEATURE = "factory_feature";
    static final String KEY_MCU_AUX_STATE = "mcu_aux_state";
    static final String KEY_MCU_VIDEO_SIGNAL = "mcu_video_signal";
    static final String KEY_MCU_DEVICE_STATE = "mcu_device_state";
    static final String KEY_MCU_CURRENT_SOURCE = "mcu_current_source";

    /** Immutable snapshot of AUX and CD/DVD hardware capabilities, signal presence, and active source. */
    public static final class State {
        public static final State EMPTY = new State(false, false, false, false, false, false, 0);

        public final boolean auxSupported;
        public final boolean auxSignal;
        public final boolean cdSupported;
        public final boolean discInserted;
        public final boolean auxAppInstalled;
        public final boolean cdAppInstalled;
        public final int activeSourceId;

        public State(boolean auxSupported, boolean auxSignal, boolean cdSupported, boolean discInserted) {
            this(auxSupported, auxSignal, cdSupported, discInserted, false, false, 0);
        }

        public State(boolean auxSupported, boolean auxSignal, boolean cdSupported, boolean discInserted,
                     boolean auxAppInstalled, boolean cdAppInstalled, int activeSourceId) {
            this.auxSupported = auxSupported;
            this.auxSignal = auxSignal;
            this.cdSupported = cdSupported;
            this.discInserted = discInserted;
            this.auxAppInstalled = auxAppInstalled;
            this.cdAppInstalled = cdAppInstalled;
            this.activeSourceId = activeSourceId;
        }

        public boolean isAuxActive() {
            return activeSourceId == SOURCE_ID_AUX;
        }

        public boolean isCdActive() {
            return activeSourceId == SOURCE_ID_DVD;
        }

        public State withDetails(boolean auxAppInstalled, boolean cdAppInstalled, int activeSourceId) {
            return new State(auxSupported, auxSignal, cdSupported, discInserted,
                    auxAppInstalled, cdAppInstalled, activeSourceId);
        }

        public State withActiveSource(int sourceId) {
            if (activeSourceId == sourceId) return this;
            return new State(auxSupported, auxSignal, cdSupported, discInserted,
                    auxAppInstalled, cdAppInstalled, sourceId);
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof State)) return false;
            State s = (State) o;
            return auxSupported == s.auxSupported
                    && auxSignal == s.auxSignal
                    && cdSupported == s.cdSupported
                    && discInserted == s.discInserted
                    && auxAppInstalled == s.auxAppInstalled
                    && cdAppInstalled == s.cdAppInstalled
                    && activeSourceId == s.activeSourceId;
        }

        @Override public int hashCode() {
            return Objects.hash(auxSupported, auxSignal, cdSupported, discInserted,
                    auxAppInstalled, cdAppInstalled, activeSourceId);
        }
    }

    private final Context context;
    private volatile Consumer<State> onState;
    private volatile Runnable onActivate;
    private volatile State current = State.EMPTY;

    private boolean started;
    private ContentObserver settingsObserver;
    private BroadcastReceiver broadcastReceiver;

    public AuxCdController(Context context) {
        this(context, null);
    }

    public AuxCdController(Context context, Consumer<State> onState) {
        if (context == null) {
            this.context = null;
        } else {
            Context app = context.getApplicationContext();
            this.context = app != null ? app : context;
        }
        this.onState = onState;
    }

    /** Pure-Java hardware state parser for unit testing and capability checks. */
    public static State parseHardwareState(int factoryFeature, int auxState, int videoSignal, int deviceState) {
        boolean auxSupported = (factoryFeature & FEATURE_AUX) != 0;
        boolean auxSignal = auxState != 0 || (videoSignal & VIDEO_SIGNAL_AUX) != 0;
        boolean cdSupported = (factoryFeature & FEATURE_DVD) != 0;
        boolean discInserted = (deviceState & DEVICE_DISK) != 0;
        return new State(auxSupported, auxSignal, cdSupported, discInserted);
    }

    public void setOnStateListener(Consumer<State> listener) {
        this.onState = listener;
    }

    public void setOnActivate(Runnable onActivate) {
        this.onActivate = onActivate;
    }

    public void start() {
        if (started || context == null) return;
        started = true;
        try {
            ContentResolver cr = context.getContentResolver();
            if (cr != null) {
                settingsObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
                    @Override public void onChange(boolean selfChange) {
                        refresh();
                    }
                };
                String[] keys = {
                        KEY_FACTORY_FEATURE,
                        KEY_MCU_AUX_STATE,
                        KEY_MCU_VIDEO_SIGNAL,
                        KEY_MCU_DEVICE_STATE,
                        KEY_MCU_CURRENT_SOURCE
                };
                for (String key : keys) {
                    Uri uri = Settings.System.getUriFor(key);
                    if (uri != null) {
                        cr.registerContentObserver(uri, false, settingsObserver);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_AUX_STATE_CHANGE);
            filter.addAction(ACTION_DEVICE_CHANGE);
            filter.addAction(ACTION_CHANGE_SOURCE);
            broadcastReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    if (intent != null && ACTION_CHANGE_SOURCE.equals(intent.getAction())
                            && intent.hasExtra(EXTRA_SOURCE_ID)) {
                        int src = intent.getByteExtra(EXTRA_SOURCE_ID, (byte) 0) & 0xFF;
                        setActiveSource(src);
                    } else {
                        refresh();
                    }
                }
            };
            context.registerReceiver(broadcastReceiver, filter);
        } catch (Exception ignored) {
        }
        refresh();
    }

    public void stop() {
        if (!started) return;
        started = false;
        if (context != null) {
            if (settingsObserver != null) {
                try {
                    context.getContentResolver().unregisterContentObserver(settingsObserver);
                } catch (Exception ignored) {
                }
                settingsObserver = null;
            }
            if (broadcastReceiver != null) {
                try {
                    context.unregisterReceiver(broadcastReceiver);
                } catch (Exception ignored) {
                }
                broadcastReceiver = null;
            }
        }
    }

    public State state() {
        return current;
    }

    public State refresh() {
        State next = readState();
        if (!next.equals(current)) {
            current = next;
            notifyState(next);
        }
        return current;
    }

    public void setActiveSource(int sourceId) {
        State next = current.withActiveSource(sourceId);
        if (!next.equals(current)) {
            current = next;
            notifyState(next);
        }
    }

    public boolean isAuxAppInstalled() {
        return isPackageInstalled(PKG_AUX);
    }

    public boolean isCdAppInstalled() {
        return isPackageInstalled(PKG_DVD);
    }

    /** Switches MCU audio routing to AUX (source 7) and announces media ownership (app 9). */
    public boolean activateAux() {
        if (context == null) return false;
        try {
            Runnable cb = onActivate;
            if (cb != null) cb.run();
            context.sendBroadcast(new Intent(ACTION_MEDIA_PLAY)
                    .putExtra(EXTRA_APP_ID, APP_ID_AUX));
            context.sendBroadcast(new Intent(ACTION_REQUEST_CHANGE_SOURCE)
                    .putExtra(EXTRA_SOURCE_ID, (byte) SOURCE_ID_AUX));
            setActiveSource(SOURCE_ID_AUX);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Switches audio to AUX and launches the vendor AUX video preview activity if installed. */
    public boolean openAuxVideo() {
        if (context == null || !isAuxAppInstalled()) return false;
        activateAux();
        try {
            Intent intent = new Intent(Intent.ACTION_MAIN)
                    .setComponent(new ComponentName(PKG_AUX, ACTIVITY_AUX))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Exception ignored) {
            try {
                PackageManager pm = context.getPackageManager();
                Intent fallback = pm != null ? pm.getLaunchIntentForPackage(PKG_AUX) : null;
                if (fallback != null) {
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(fallback);
                    return true;
                }
            } catch (Exception ignored2) {
            }
            return false;
        }
    }

    /** Switches MCU audio routing to CD/DVD disc (source 1) and announces media ownership (app 5). */
    public boolean activateCd() {
        if (context == null) return false;
        try {
            Runnable cb = onActivate;
            if (cb != null) cb.run();
            context.sendBroadcast(new Intent(ACTION_MEDIA_PLAY)
                    .putExtra(EXTRA_APP_ID, APP_ID_DVD));
            context.sendBroadcast(new Intent(ACTION_REQUEST_CHANGE_SOURCE)
                    .putExtra(EXTRA_SOURCE_ID, (byte) SOURCE_ID_DVD));
            setActiveSource(SOURCE_ID_DVD);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Returns MCU audio routing back to Android (source 0). */
    public void releaseToAndroid() {
        if (context == null) return;
        try {
            context.sendBroadcast(new Intent(ACTION_REQUEST_CHANGE_SOURCE)
                    .putExtra(EXTRA_SOURCE_ID, (byte) 0));
            setActiveSource(0);
        } catch (Exception ignored) {
        }
    }

    public boolean playPause() {
        return sendMcuKey(KEY_PLAY_PAUSE);
    }

    public boolean nextTrack() {
        return sendMcuKey(KEY_NEXT);
    }

    public boolean prevTrack() {
        return sendMcuKey(KEY_PREVIOUS);
    }

    public boolean eject() {
        return sendMcuKey(KEY_EJECT);
    }

    private boolean sendMcuKey(byte keyCode) {
        if (context == null) return false;
        try {
            context.sendBroadcast(new Intent(ACTION_KEY_VALUE)
                    .putExtra(EXTRA_KEY_VALUE, keyCode));
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private State readState() {
        int factoryFeature = readSysInt(KEY_FACTORY_FEATURE, 0);
        int auxState = readSysInt(KEY_MCU_AUX_STATE, 0);
        int videoSignal = readSysInt(KEY_MCU_VIDEO_SIGNAL, 0);
        int deviceState = readSysInt(KEY_MCU_DEVICE_STATE, 0);
        int activeSource = readSysInt(KEY_MCU_CURRENT_SOURCE, 0);
        State parsed = parseHardwareState(factoryFeature, auxState, videoSignal, deviceState);
        return parsed.withDetails(isAuxAppInstalled(), isCdAppInstalled(), activeSource);
    }

    private int readSysInt(String key, int def) {
        if (context == null) return def;
        try {
            ContentResolver cr = context.getContentResolver();
            if (cr == null) return def;
            return Settings.System.getInt(cr, key, def);
        } catch (Exception ignored) {
            return def;
        }
    }

    private boolean isPackageInstalled(String pkg) {
        if (context == null || pkg == null || pkg.isEmpty()) return false;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) return false;
            pm.getPackageInfo(pkg, 0);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void notifyState(State state) {
        Consumer<State> listener = onState;
        if (listener != null) {
            try {
                listener.accept(state);
            } catch (Exception ignored) {
            }
        }
    }
}
