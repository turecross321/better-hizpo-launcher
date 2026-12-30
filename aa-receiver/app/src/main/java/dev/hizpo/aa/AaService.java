package dev.hizpo.aa;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import dev.hizpo.aa.ipc.IAaCallback;
import dev.hizpo.aa.ipc.IAaReceiver;
import dev.hizpo.aa.ipc.MetadataServer;
import dev.hizpo.aa.protocol.AaSession;
import dev.hizpo.aa.protocol.VideoDecoder;
import dev.hizpo.aa.transport.AaTransport;
import dev.hizpo.aa.zbt.AaWifiBootstrap;
import dev.hizpo.aa.zbt.BtConnector;
import dev.hizpo.aa.zbt.SoftApController;
import dev.hizpo.aa.zbt.ZbtClient;

/**
 * Foreground service owning the Android Auto receiver lifecycle, gocsdk_8800 :3152 bridge,
 * SoftAP bootstrap, AAP v2 session, and 127.0.0.1:1555 metadata server.
 */
public final class AaService extends Service {
    private static final String TAG = "206AaService";
    private static final int TCP_PORT = 5277;
    private static final int TCP_ACCEPT_SLICE_MS = 2_000;
    private static final int TCP_ACCEPT_TIMEOUT_MS = 25_000;
    private static final long NO_RFCOMM_FAST_FAIL_MS = 14_000L;
    private static final long BT_WAKE_WINDOW_MS = 10_000L;
    private static final long POST_WAKE_LOCKED_CHECK_MS = 12_000L;
    private static final long SESSION_STALE_MS = 15_000L;
    private static final String CHANNEL_ID = "aa_service";
    private static final String ERR_PHONE_LOCKED = "Unlock phone to connect";
    private static final long[] UNLOCK_BACKOFF_MS = {3_000L, 4_000L, 5_000L, 6_000L};
    private static final int FAST_UNLOCK_PROBES = 40;

    public static final String ACTION_START = "dev.hizpo.aa.action.START";
    public static final String ACTION_CONNECT = "dev.hizpo.aa.action.CONNECT";
    public static final String ACTION_QUERY_STATE = "dev.hizpo.aa.action.QUERY_STATE";
    public static final String ACTION_HIDE = "dev.hizpo.aa.action.HIDE";
    public static final String ACTION_DISCONNECT = "dev.hizpo.aa.action.DISCONNECT";
    public static final String ACTION_CONFIG = "dev.hizpo.aa.action.CONFIG";
    public static final String ACTION_NIGHT_MODE = "dev.hizpo.aa.action.NIGHT_MODE";
    public static final String ACTION_BACKCAR = "dev.hizpo.aa.action.BACKCAR";
    public static final String ACTION_MEDIA_KEY = "dev.hizpo.aa.action.MEDIA_KEY";
    public static final String ACTION_STATE = "dev.hizpo.aa.STATE";

    private static final String ACTION_MCU_STATE_CHANGE = "com.nwd.action.ACTION_MCU_STATE_CHANGE";
    private static final String ACTION_MCU_POWER_OFF = "com.nwd.action.ACTION_MCU_POWER_OFF";
    private static final String ACTION_MCU_ACC_OFF = "com.nwd.action.ACTION_MCU_ACC_OFF";
    private static final String ACTION_AUTO_SLEEP_WAKE = "com.nwd.ACTION_AUTO_SLEEP_WAKE_STATE";
    private static final String ACTION_ILL_STATE_CHANGE = "com.nwd.ACTION_ILL_STATE_CHANGE";

    private static volatile AaService instance;

    private final Object stateLock = new Object();
    private final Object retryLock = new Object();
    private final Object nightLock = new Object();
    private final AtomicLong attemptSeq = new AtomicLong();
    private final AtomicLong wakeEpoch = new AtomicLong();
    private final ExecutorService exec = Executors.newCachedThreadPool();
    private final ExecutorService sessionExec = Executors.newSingleThreadExecutor(r -> new Thread(r, "206AaLifecycle"));
    private final ExecutorService zbtTxExec = Executors.newSingleThreadExecutor(r -> new Thread(r, "206ZbtTx"));
    private final ExecutorService controlExec = Executors.newSingleThreadExecutor();
    private final ExecutorService touchExec = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService retryExec = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "206AaRetry"));
    private final VideoDecoder videoDecoder = new VideoDecoder();
    private MetadataServer metadataServer;
    private ZbtClient zbtClient;
    private SoftApController softAp;
    private AaWifiBootstrap wifiBootstrap;
    private volatile ServerSocket tcpServer;
    private volatile AaSession activeSession;
    private volatile boolean connectingAttempt;
    private volatile boolean destroyed;
    private volatile boolean sleeping;
    private volatile boolean autoConnect = true;
    private volatile String currentState = "";
    private volatile String currentStage = "idle";
    private volatile String lastError = "";
    private volatile String currentPhone = "";
    private volatile String localBtMac = "";
    private volatile String localBtName = "";
    private volatile SoftApController.ApInfo activeAp;
    private volatile boolean uiVisible;
    private volatile boolean surfaceReady;
    private volatile boolean backcarActive;
    private volatile boolean btAaConnected;
    private volatile boolean manualConnectPending;
    private volatile boolean suppressAutoReconnectForBtSession;
    private volatile boolean phoneLockedMode;
    private volatile boolean phoneLockedHadBtAa;
    private volatile int unlockRetryAttempt;
    private volatile int tcpRetryCount;
    private volatile long btWakingUntilMs;
    private volatile long lastAutoBtWakeMs;
    private volatile long lastSleepOffset;
    private volatile boolean nightMode;
    private ContentObserver lightsObserver;
    private boolean lightsObserverRegistered;
    private volatile int density = 220;
    private volatile int driverPos = 0;
    private volatile int videoRes = 2;
    private volatile int videoFps = 1;

    private ScheduledFuture<?> retryFuture;
    private ScheduledFuture<?> btWakeFuture;
    private ScheduledFuture<?> zbtWatchdogFuture;
    private ScheduledFuture<?> postWakeCheckFuture;
    private ScheduledFuture<?> aaAudioIdleFuture;
    private long postWakeCheckEpoch = -1;

    private final Object aaMediaLock = new Object();
    private volatile MediaSession mediaSession;
    private volatile Thread metaClientThread;
    private volatile Socket metaClientSocket;
    private boolean aaMediaPlaying;
    private boolean aaMediaHasStatus;
    private boolean aaNotifMediaMode;
    private String aaMediaSong = "", aaMediaArtist = "", aaMediaSource = "";
    private long aaMediaDurationMs, aaMediaPositionMs, aaMediaUpdatedMs;
    private Bitmap aaMediaArt;
    private int aaMediaArtHash;
    private long lastAudioSpectrumMs;

    public static boolean isRunning() {
        return instance != null;
    }

    private void postZbt(Runnable task) {
        if (destroyed || task == null) return;
        try {
            zbtTxExec.execute(() -> {
                if (!destroyed && !sleeping) task.run();
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    // Queue work against the current attempt. Detach and enqueue its cleanup under the
    // same lock so a wake can never start a fresh AP ahead of the old session's cleanup.
    private void postSession(Runnable task) {
        synchronized (stateLock) {
            if (destroyed) return;
            long gen = attemptSeq.get();
            sessionExec.execute(() -> {
                if (!destroyed && !sleeping && attemptSeq.get() == gen) task.run();
            });
        }
    }

    private void queueWirelessSession() {
        synchronized (stateLock) {
            long gen = attemptSeq.get();
            postSession(() -> startWirelessSession(gen));
        }
    }

    private static final class NoRfcommResponseException extends IOException {
        NoRfcommResponseException() { super("no_rfcomm_response"); }
    }

    private static final class WifiJoinFailedException extends IOException {
        WifiJoinFailedException(int status) { super("wifi_join_failed=" + status); }
    }

    public static void attachSurface(android.view.Surface surface) {
        attachSurface(surface, false);
    }

    private static void attachSurface(android.view.Surface surface, boolean takeOwnership) {
        AaService s = instance;
        if (s == null) {
            if (takeOwnership && surface != null) {
                try { surface.release(); } catch (Exception ignored) { }
            }
            return;
        }
        s.surfaceReady = surface != null && surface.isValid();
        s.videoDecoder.setSurface(surface, takeOwnership);
        s.syncVideoFocus();
    }

    public static void setUiActive(boolean active) {
        AaService s = instance;
        if (s == null) return;
        s.uiVisible = active;
        s.syncVideoFocus();
        s.emitState();
    }

    private void syncVideoFocus() {
        controlExec.execute(() -> {
            AaSession sess = activeSession;
            if (sess == null) return;
            final boolean focus = uiVisible && surfaceReady && !backcarActive;
            sess.setVideoFocus(focus);
        });
    }

    public static void dispatchTouch(android.view.MotionEvent ev, int w, int h) {
        AaService s = instance;
        final AaSession sess = s != null ? s.activeSession : null;
        if (sess != null) {
            final android.view.MotionEvent copy = android.view.MotionEvent.obtain(ev);
            s.touchExec.execute(() -> {
                try {
                    sess.sendTouchEvent(copy, w, h);
                } finally {
                    copy.recycle();
                }
            });
        }
    }

    private final BroadcastReceiver cmdRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            switch (intent.getAction()) {
                case ACTION_CONNECT:
                    handleConnectRequest();
                    break;
                case ACTION_QUERY_STATE:
                    checkAndCleanStaleSession(false);
                    broadcastStateOnly();
                    break;
                case ACTION_HIDE:
                    uiVisible = false;
                    syncVideoFocus();
                    emitState();
                    ProjectionActivity.exitToHome(AaService.this);
                    break;
                case ACTION_DISCONNECT: {
                    manualConnectPending = false;
                    suppressAutoReconnectForBtSession = true;
                    phoneLockedMode = false;
                    phoneLockedHadBtAa = false;
                    btWakingUntilMs = 0L;
                    cancelAllRetries();
                    boolean restoreWifi = intent.getBooleanExtra("restoreWifi", true);
                    teardownSessionAsync(restoreWifi, true);
                    break;
                }
                case ACTION_CONFIG: {
                    applyConfigExtras(intent);
                    if (intent.getBooleanExtra("applyNow", false) && activeSession != null) {
                        postSession(AaService.this::reconnectFastForConfig);
                    }
                    break;
                }
                case ACTION_NIGHT_MODE:
                    applyNightMode(intent.getBooleanExtra("night", false), "intent");
                    break;
                case ACTION_ILL_STATE_CHANGE:
                    applyNightMode(readIllStateExtra(intent), "ill_broadcast");
                    break;
                case ACTION_BACKCAR:
                    backcarActive = intent.getBooleanExtra("active", false);
                    syncVideoFocus();
                    break;
                case ACTION_MEDIA_KEY: {
                    final int keyCode = normalizeKeyCode(intent.getIntExtra("keyCode", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
                    controlExec.execute(() -> {
                        AaSession sess = activeSession;
                        if (sess != null) sess.sendMediaKey(keyCode);
                    });
                    break;
                }
                case ACTION_MCU_POWER_OFF:
                case ACTION_MCU_ACC_OFF:
                case Intent.ACTION_SCREEN_OFF:
                    onHeadUnitSleep(intent.getAction());
                    break;
                case ACTION_MCU_STATE_CHANGE: {
                    int mcu = BootReceiver.readNumericExtra(intent, "extra_mcu_state", -1);
                    if (mcu == 3 || mcu == 0) {
                        onHeadUnitSleep("MCU state=" + mcu);
                    } else if (mcu == 1) {
                        onHeadUnitWake("MCU state=1", true);
                    }
                    break;
                }
                case ACTION_AUTO_SLEEP_WAKE: {
                    int s = BootReceiver.readNumericExtra(intent, "extra_sleep_wake_state", -1);
                    if (s == 0) {
                        onHeadUnitSleep("auto sleep");
                    } else if (s == 1 || s == 2) {
                        onHeadUnitWake("auto wake=" + s, true);
                    }
                    break;
                }
                case Intent.ACTION_SCREEN_ON:
                    onHeadUnitWake("screen on", false);
                    break;
                case Intent.ACTION_USER_UNLOCKED:
                    reloadPrefs();
                    postZbt(() -> zbtClient.setEnabled(autoConnect || manualConnectPending));
                    ZlinkKiller.enforceAsync(AaService.this, false, AaService.this::onZlinkEnforced);
                    if (!sleeping && autoConnect && !suppressAutoReconnectForBtSession) {
                        final long epoch = wakeEpoch.get();
                        postSession(() -> proactiveAutoConnect(epoch));
                    }
                    break;
                case Intent.ACTION_SHUTDOWN:
                    onHeadUnitSleep("shutdown");
                    break;
            }
        }
    };

    private static long elapsedMs() {
        long t = SystemClock.elapsedRealtime();
        return t > 0L ? t : (System.nanoTime() / 1_000_000L);
    }

    private static long currentSleepOffset() {
        return SystemClock.elapsedRealtime() - SystemClock.uptimeMillis();
    }

    private boolean checkDeepSleepJump() {
        synchronized (stateLock) {
            long offset = currentSleepOffset();
            long delta = offset - lastSleepOffset;
            lastSleepOffset = offset;
            return delta > 2000L;
        }
    }

    private void checkAndCleanStaleSession(boolean restoreWifi) {
        boolean slept = checkDeepSleepJump();
        AaSession sess = activeSession;
        boolean stale = sess != null && sess.isStale(SESSION_STALE_MS);
        if (!slept && !stale) return;
        Log.w(TAG, "Cleaning stale session (slept=" + slept + " stale=" + stale + ")");
        // A deep-sleep jump can happen while idle in phone_locked or bt_waking.
        // Invalidate those timers and queued starts just like an active session.
        final long epoch = wakeEpoch.incrementAndGet();
        cancelAllRetries();
        btAaConnected = false;
        currentPhone = "";
        manualConnectPending = false;
        suppressAutoReconnectForBtSession = false;
        phoneLockedMode = false;
        phoneLockedHadBtAa = false;
        btWakingUntilMs = 0L;
        teardownSessionAsync(restoreWifi, true);
        if (!sleeping && zbtClient != null) {
            final long since = elapsedMs();
            postZbt(() -> zbtClient.rearm(autoConnect || manualConnectPending));
            scheduleZbtWatchdog(since);
            if (autoConnect) postSession(() -> proactiveAutoConnect(epoch));
        }
    }

    private void onHeadUnitSleep(String reason) {
        Log.i(TAG, "Head unit sleep (" + reason + ") -> tearing down AA session");
        sleeping = true;
        wakeEpoch.incrementAndGet();
        cancelAllRetries();
        btAaConnected = false;
        currentPhone = "";
        manualConnectPending = false;
        suppressAutoReconnectForBtSession = false;
        phoneLockedMode = false;
        phoneLockedHadBtAa = false;
        btWakingUntilMs = 0L;
        teardownSessionAsync(false, true);
    }

    private void onHeadUnitWake(String reason, boolean forceResetSession) {
        sleeping = false;
        final long epoch = wakeEpoch.incrementAndGet();
        ZlinkKiller.enforceAsync(this, true, this::onZlinkEnforced);
        boolean slept = checkDeepSleepJump();
        AaSession sess = activeSession;
        boolean stale = sess != null && sess.isStale(SESSION_STALE_MS);
        Log.i(TAG, "Head unit wake (" + reason + " force=" + forceResetSession
                + " slept=" + slept + " stale=" + stale + ")");
        if (forceResetSession || slept || stale) {
            cancelAllRetries();
            btAaConnected = false;
            manualConnectPending = false;
            suppressAutoReconnectForBtSession = false;
            phoneLockedMode = false;
            phoneLockedHadBtAa = false;
            unlockRetryAttempt = 0;
            tcpRetryCount = 0;
            btWakingUntilMs = 0L;
            teardownSessionAsync(false, true);
            if (zbtClient != null) {
                final long wakeAt = elapsedMs();
                postZbt(() -> { if (zbtClient != null) zbtClient.rearm(autoConnect); });
                scheduleZbtWatchdog(wakeAt);
            }
        } else {
            suppressAutoReconnectForBtSession = false;
            if (zbtClient != null) postZbt(() -> { if (zbtClient != null) zbtClient.requestLinkInfo(); });
        }
        refreshNightModeFromSettingsAsync("wake_refresh");
        if (autoConnect) postSession(() -> proactiveAutoConnect(epoch));
    }

    private void onZlinkEnforced(boolean killedOrDisabled) {
        if (!sleeping && killedOrDisabled && zbtClient != null && activeSession == null && !connectingAttempt) {
            Log.i(TAG, "Re-arming ZBT bridge after stopping Z-Link");
            postZbt(() -> { if (zbtClient != null) zbtClient.rearm(autoConnect || manualConnectPending); });
        }
    }

    private void scheduleZbtWatchdog(long sinceElapsedMs) {
        synchronized (retryLock) {
            if (destroyed || sleeping) return;
            if (zbtWatchdogFuture != null) zbtWatchdogFuture.cancel(false);
            zbtWatchdogFuture = retryExec.schedule(() -> {
                if (!sleeping && zbtClient != null && activeSession == null && !zbtClient.hasAnyRxSince(sinceElapsedMs)) {
                    Log.w(TAG, "ZBT bridge did not answer after wake -> forcing :3152 reconnect");
                    zbtClient.forceReconnect();
                }
            }, 1500L, TimeUnit.MILLISECONDS);
        }
    }

    private void cancelAllRetries() {
        synchronized (retryLock) {
            if (retryFuture != null) {
                retryFuture.cancel(false);
                retryFuture = null;
            }
            if (btWakeFuture != null) {
                btWakeFuture.cancel(false);
                btWakeFuture = null;
            }
            if (zbtWatchdogFuture != null) {
                zbtWatchdogFuture.cancel(false);
                zbtWatchdogFuture = null;
            }
            if (postWakeCheckFuture != null) {
                postWakeCheckFuture.cancel(false);
                postWakeCheckFuture = null;
            }
            if (aaAudioIdleFuture != null) {
                aaAudioIdleFuture.cancel(false);
                aaAudioIdleFuture = null;
            }
        }
    }

    private void reloadPrefs() {
        SharedPreferences prefs = AaPrefs.get(this);
        if (prefs != null) {
            autoConnect = prefs.getBoolean("autoConnect", true);
            density = prefs.getInt("density", 220);
            driverPos = prefs.getInt("driverPos", 0);
            videoRes = prefs.getInt("videoRes", 2);
            videoFps = prefs.getInt("videoFps", 1);
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        destroyed = false;
        sleeping = false;
        lastSleepOffset = currentSleepOffset();
        reloadPrefs();
        try {
            nightMode = Settings.System.getInt(getContentResolver(), "high_beam_state", 0) != 0;
        } catch (RuntimeException ignored) { }

        startForegroundNotification();
        initMediaSession();
        ZlinkKiller.enforceAsync(this, true, this::onZlinkEnforced);

        videoDecoder.setOnKeyframeNeeded(() -> controlExec.execute(() -> {
            AaSession sess = activeSession;
            if (sess != null && uiVisible && surfaceReady && !backcarActive) {
                sess.requestVideoKeyframe();
            }
        }));
        metadataServer = new MetadataServer();
        metadataServer.start();
        startMetaClient();
        softAp = new SoftApController(this);
        zbtClient = new ZbtClient(new ZbtClient.Listener() {
            @Override public void onZbtConnected() {
                if (activeSession == null && !connectingAttempt) {
                    zbtClient.setPhoneLinkState(false);
                    zbtClient.setA2dpEnabled(true);
                }
            }

            @Override public void onZbtDisconnected() {
                btAaConnected = false;
            }

            @Override public void onHfpLinkChanged() {
                if (phoneLockedMode && BtConnector.getBtState(AaService.this) == 0 && !btAaConnected) {
                    exitPhoneLockedToIdle();
                } else if (autoConnect && !sleeping && !manualConnectPending && !phoneLockedMode
                        && !btAaConnected && !suppressAutoReconnectForBtSession
                        && activeSession == null && !connectingAttempt && BtConnector.getBtState(AaService.this) >= 2) {
                    schedulePostWakeCheck(wakeEpoch.get());
                }
            }

            @Override public void onBtLinkChanged(boolean aaConnected, String localMac, String localName, String phoneMac, String phoneName) {
                btAaConnected = aaConnected;
                if (localMac != null && !localMac.isEmpty()) localBtMac = localMac;
                if (localName != null && !localName.isEmpty()) localBtName = localName;
                if (phoneName != null && !phoneName.isEmpty()) currentPhone = phoneName;
                if (!aaConnected) {
                    suppressAutoReconnectForBtSession = false;
                    phoneLockedHadBtAa = false;
                }
                Log.i(TAG, "onBtLinkChanged aa=" + aaConnected + " auto=" + autoConnect
                        + " manual=" + manualConnectPending + " suppress=" + suppressAutoReconnectForBtSession
                        + " locked=" + phoneLockedMode + " lockedHadAa=" + phoneLockedHadBtAa
                        + " activeSess=" + (activeSession != null) + " connecting=" + connectingAttempt);
                if (sleeping) {
                    emitState();
                    return;
                }
                if (aaConnected && phoneLockedMode && phoneLockedHadBtAa) {
                    // Phone was already on AA RFCOMM while locked; wait for RFCOMM unlock probe reply
                    // rather than repeatedly thrashing SoftAP on redundant MSG_LINK_INFO frames.
                    emitState();
                    return;
                }
                if (aaConnected && ((autoConnect && !suppressAutoReconnectForBtSession) || manualConnectPending)
                        && activeSession == null && !connectingAttempt) {
                    btWakingUntilMs = 0L;
                    phoneLockedMode = false;
                    phoneLockedHadBtAa = false;
                    unlockRetryAttempt = 0;
                    tcpRetryCount = 0;
                    cancelAllRetries();
                    queueWirelessSession();
                } else if (!aaConnected && activeSession == null && !connectingAttempt) {
                    boolean stillWaking = elapsedMs() < btWakingUntilMs && manualConnectPending;
                    boolean keepPhoneLocked = phoneLockedMode && BtConnector.getBtState(AaService.this) >= 2;
                    if (stillWaking || keepPhoneLocked) {
                        if (keepPhoneLocked && currentPhone.isEmpty()) {
                            currentPhone = BtConnector.getConnectedPhoneName(AaService.this);
                        }
                        emitState();
                        return;
                    }
                    if (phoneLockedMode) {
                        exitPhoneLockedToIdle();
                        return;
                    }
                    currentPhone = "";
                    if ("bt_waking".equals(currentStage) || "phone_locked".equals(currentStage) || "connecting".equals(currentState)) {
                        synchronized (stateLock) {
                            if (activeSession == null && !connectingAttempt) {
                                currentState = "";
                                currentStage = "idle";
                                if (ERR_PHONE_LOCKED.equals(lastError)) {
                                    lastError = "";
                                }
                            }
                        }
                    }
                    emitState();
                } else {
                    emitState();
                }
            }

            @Override public void onRfcommData(byte[] data) {
                if (!destroyed && !sleeping && !suppressAutoReconnectForBtSession && wifiBootstrap != null) {
                    wifiBootstrap.onRfcommData(data);
                }
            }
        });
        wifiBootstrap = new AaWifiBootstrap(zbtClient, TCP_PORT, new AaWifiBootstrap.Listener() {
            @Override public void onPhoneRfcommReady() {
                if (!sleeping && (autoConnect || manualConnectPending) && !suppressAutoReconnectForBtSession
                        && activeSession == null && !connectingAttempt) {
                    Log.i(TAG, "Phone RFCOMM probe answered -> starting wireless session");
                    phoneLockedMode = false;
                    phoneLockedHadBtAa = false;
                    unlockRetryAttempt = 0;
                    cancelAllRetries();
                    queueWirelessSession();
                }
            }

            @Override public void onWifiConnectStatus(int status) {
                if (status != 0) {
                    Log.w(TAG, "Phone reported WifiConnectStatus=" + status);
                }
            }
        });
        zbtClient.start(autoConnect);

        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_CONNECT);
        f.addAction(ACTION_QUERY_STATE);
        f.addAction(ACTION_HIDE);
        f.addAction(ACTION_DISCONNECT);
        f.addAction(ACTION_CONFIG);
        f.addAction(ACTION_NIGHT_MODE);
        f.addAction(ACTION_ILL_STATE_CHANGE);
        f.addAction(ACTION_BACKCAR);
        f.addAction(ACTION_MEDIA_KEY);
        f.addAction(ACTION_MCU_STATE_CHANGE);
        f.addAction(ACTION_MCU_POWER_OFF);
        f.addAction(ACTION_MCU_ACC_OFF);
        f.addAction(ACTION_AUTO_SLEEP_WAKE);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_UNLOCKED);
        f.addAction(Intent.ACTION_SHUTDOWN);
        registerReceiver(cmdRx, f);

        lightsObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean selfChange) {
                refreshNightModeFromSettingsAsync("settings_observer");
            }
        };
        try {
            getContentResolver().registerContentObserver(
                    Settings.System.getUriFor("high_beam_state"), false, lightsObserver);
            lightsObserverRegistered = true;
        } catch (RuntimeException ignored) { }

        emitState();
    }

    private void applyConfigExtras(Intent intent) {
        if (intent == null) return;
        SharedPreferences prefs = AaPrefs.get(this);
        SharedPreferences.Editor ed = prefs != null ? prefs.edit() : null;
        boolean prefsChanged = false;
        if (intent.hasExtra("autoConnect")) {
            final boolean en = intent.getBooleanExtra("autoConnect", true);
            autoConnect = en;
            if (ed != null) { ed.putBoolean("autoConnect", en); prefsChanged = true; }
            if (zbtClient != null) postZbt(() -> { if (zbtClient != null) zbtClient.setEnabled(en); });
            if (!en && currentState.isEmpty()) {
                phoneLockedMode = false;
                phoneLockedHadBtAa = false;
                manualConnectPending = false;
                cancelAllRetries();
                teardownSessionAsync(false, true);
            }
        }
        int d = intent.getIntExtra("density", -1);
        if (d >= 120 && d <= 360) { density = d; if (ed != null) { ed.putInt("density", d); prefsChanged = true; } }
        int dp = intent.getIntExtra("driverPos", -1);
        if (dp == 0 || dp == 1) { driverPos = dp; if (ed != null) { ed.putInt("driverPos", dp); prefsChanged = true; } }
        int vr = intent.getIntExtra("videoRes", -1);
        if (vr >= 1 && vr <= 3) { videoRes = vr; if (ed != null) { ed.putInt("videoRes", vr); prefsChanged = true; } }
        int vf = intent.getIntExtra("videoFps", -1);
        if (vf == 1 || vf == 2) { videoFps = vf; if (ed != null) { ed.putInt("videoFps", vf); prefsChanged = true; } }
        if (intent.hasExtra("night")) nightMode = intent.getBooleanExtra("night", nightMode);
        if (prefsChanged && ed != null) ed.apply();
    }

    private void handleConnectRequest() {
        sleeping = false;
        wakeEpoch.incrementAndGet();
        checkAndCleanStaleSession(false);
        ZlinkKiller.enforceAsync(this, true, this::onZlinkEnforced);
        Log.i(TAG, "handleConnectRequest activeSess=" + (activeSession != null)
                + " connecting=" + connectingAttempt + " btAa=" + btAaConnected);
        if (activeSession != null) {
            emitState();
            return;
        }
        if (connectingAttempt) {
            if ("tcp_wait".equals(currentStage) && wifiBootstrap != null && !wifiBootstrap.hasAnyRfcommResponse()) {
                postZbt(() -> { if (wifiBootstrap != null) wifiBootstrap.resendVersionRequestIfNoResponse(); });
            }
            emitState();
            return;
        }
        cancelAllRetries();
        manualConnectPending = true;
        suppressAutoReconnectForBtSession = false;
        phoneLockedMode = false;
        phoneLockedHadBtAa = false;
        unlockRetryAttempt = 0;
        tcpRetryCount = 0;
        lastError = "";

        if (btAaConnected && zbtClient != null && zbtClient.isConnected()) {
            btWakingUntilMs = 0L;
            queueWirelessSession();
        } else {
            synchronized (stateLock) {
                if (activeSession == null && !connectingAttempt) {
                    currentStage = "bt_waking";
                    btWakingUntilMs = elapsedMs() + BT_WAKE_WINDOW_MS;
                }
            }
            emitState();
            startBtWakeMonitor();
        }
    }

    private void reconnectIdlePhone(long epoch) {
        synchronized (stateLock) {
            if (destroyed || sleeping || wakeEpoch.get() != epoch) return;
            exec.execute(() -> BtConnector.connectLastPhoneIfIdle(this, () ->
                    !destroyed && !sleeping && wakeEpoch.get() == epoch && !suppressAutoReconnectForBtSession
                            && (autoConnect || manualConnectPending) && !btAaConnected
                            && !connectingAttempt && activeSession == null));
        }
    }

    private void startBtWakeMonitor() {
        final long epoch = wakeEpoch.get();
        postZbt(() -> {
            if (zbtClient != null) zbtClient.rearm(true);
        });
        reconnectIdlePhone(epoch);
        final long[] lastBtConnectTry = {elapsedMs()};
        final boolean[] extendedForHfp = {false};
        final ScheduledFuture<?>[] monitor = new ScheduledFuture<?>[1];
        synchronized (retryLock) {
            if (btWakeFuture != null) btWakeFuture.cancel(false);
            if (destroyed || sleeping || !manualConnectPending) return;
            btWakeFuture = monitor[0] = retryExec.scheduleAtFixedRate(() -> {
                if (sleeping || activeSession != null || connectingAttempt || btAaConnected || !manualConnectPending) {
                    stopBtWakeFuture(monitor[0]);
                    return;
                }
                long now = elapsedMs();
                int btState = BtConnector.getBtState(AaService.this);
                if (btState >= 2 && !extendedForHfp[0] && (btWakingUntilMs - now) < 5_000L) {
                    // HFP just came up near the end of the wake window; give AA RFCOMM time to open.
                    extendedForHfp[0] = true;
                    btWakingUntilMs = now + 5_000L;
                }
                if (now >= btWakingUntilMs) {
                    if (!stopBtWakeFuture(monitor[0])) return;
                    btWakingUntilMs = 0L;
                    if (btState >= 2 && zbtClient != null && zbtClient.isConnected()) {
                        postSession(() -> enterPhoneLockedState("HFP connected without AA RFCOMM during connect", true));
                    } else {
                        manualConnectPending = false;
                        synchronized (stateLock) {
                            if (activeSession == null && !connectingAttempt && "bt_waking".equals(currentStage)) {
                                currentState = "";
                                currentStage = "idle";
                            }
                        }
                        emitState();
                    }
                    return;
                }
                if (zbtClient != null) {
                    if (!zbtClient.isResponsive(3000L)) {
                        zbtClient.forceReconnect();
                    } else {
                        postZbt(() -> { if (zbtClient != null) zbtClient.requestLinkInfo(); });
                    }
                }
                if (btState == 0 && (now - lastBtConnectTry[0] >= 3500L)) {
                    lastBtConnectTry[0] = now;
                    reconnectIdlePhone(epoch);
                }
            }, 1500L, 1500L, TimeUnit.MILLISECONDS);
        }
    }

    private boolean stopBtWakeFuture(ScheduledFuture<?> owner) {
        synchronized (retryLock) {
            if (btWakeFuture != owner || owner == null) return false;
            owner.cancel(false);
            btWakeFuture = null;
            return true;
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        ZlinkKiller.enforceAsync(this, true, this::onZlinkEnforced);
        if (intent == null) {
            checkAndCleanStaleSession(false);
            emitState();
            return START_STICKY;
        }
        checkAndCleanStaleSession(false);
        applyConfigExtras(intent);
        String act = intent.getAction();
        if (ACTION_START.equals(act)) {
            sleeping = false;
            final long epoch = wakeEpoch.incrementAndGet();
            if (zbtClient != null && activeSession == null && !connectingAttempt) {
                postZbt(() -> { if (zbtClient != null) zbtClient.rearm(autoConnect); });
            }
            if (autoConnect && !suppressAutoReconnectForBtSession && activeSession == null && !connectingAttempt) {
                postSession(() -> proactiveAutoConnect(epoch));
            }
            emitState();
        } else if (ACTION_CONNECT.equals(act)) {
            handleConnectRequest();
        } else if (ACTION_QUERY_STATE.equals(act)) {
            broadcastStateOnly();
        }
        return START_STICKY;
    }

    private final android.os.RemoteCallbackList<IAaCallback> aidlCallbacks =
            new android.os.RemoteCallbackList<>();
    private final IAaReceiver.Stub aidlBinder = new IAaReceiver.Stub() {
        @Override public void registerCallback(IAaCallback cb) {
            if (cb != null) {
                aidlCallbacks.register(cb);
                checkAndCleanStaleSession(false);
                String btName = !localBtName.isEmpty() ? localBtName
                        : (zbtClient != null ? zbtClient.getLocalName() : "");
                try {
                    cb.onStateChanged(currentState, currentStage, lastError,
                            btName != null ? btName : "", currentPhone, uiVisible);
                } catch (android.os.RemoteException ignored) { }
            }
        }

        @Override public void unregisterCallback(IAaCallback cb) {
            if (cb != null) aidlCallbacks.unregister(cb);
        }

        @Override public void attachSurface(android.view.Surface surface, int width, int height) {
            AaService.attachSurface(surface, true);
        }

        @Override public void setVideoFocus(boolean projected) {
            AaService.setUiActive(projected);
        }

        @Override public void dispatchTouch(android.view.MotionEvent event, int viewWidth, int viewHeight) {
            if (event != null) AaService.dispatchTouch(event, viewWidth, viewHeight);
        }

        @Override public void sendKey(int keyCode) {
            final int normalized = normalizeKeyCode(keyCode);
            controlExec.execute(() -> {
                AaSession sess = activeSession;
                if (sess != null) sess.sendMediaKey(normalized);
            });
        }

        @Override public void setNightMode(boolean night) {
            applyNightMode(night, "aidl");
        }

        @Override public void setBackcar(boolean active) {
            backcarActive = active;
            syncVideoFocus();
        }

        @Override public void updateConfig(boolean autoConn, int dens, int drvPos, int vr, int vf, boolean applyNow) {
            SharedPreferences prefs = AaPrefs.get(AaService.this);
            SharedPreferences.Editor ed = prefs != null ? prefs.edit() : null;
            autoConnect = autoConn;
            if (ed != null) ed.putBoolean("autoConnect", autoConn);
            if (zbtClient != null) postZbt(() -> { if (zbtClient != null) zbtClient.setEnabled(autoConn); });
            if (!autoConn && currentState.isEmpty()) {
                phoneLockedMode = false;
                phoneLockedHadBtAa = false;
                manualConnectPending = false;
                cancelAllRetries();
                teardownSessionAsync(false, true);
            }
            if (dens >= 120 && dens <= 360) { density = dens; if (ed != null) ed.putInt("density", dens); }
            if (drvPos == 0 || drvPos == 1) { driverPos = drvPos; if (ed != null) ed.putInt("driverPos", drvPos); }
            if (vr >= 1 && vr <= 3) { videoRes = vr; if (ed != null) ed.putInt("videoRes", vr); }
            if (vf == 1 || vf == 2) { videoFps = vf; if (ed != null) ed.putInt("videoFps", vf); }
            if (ed != null) ed.apply();
            if (applyNow && activeSession != null) {
                postSession(AaService.this::reconnectFastForConfig);
            }
        }

        @Override public void connect() {
            handleConnectRequest();
        }

        @Override public void disconnect(boolean restoreWifi) {
            manualConnectPending = false;
            suppressAutoReconnectForBtSession = true;
            phoneLockedMode = false;
            phoneLockedHadBtAa = false;
            btWakingUntilMs = 0L;
            cancelAllRetries();
            teardownSessionAsync(restoreWifi, true);
        }
    };

    @Override public void onDestroy() {
        destroyed = true;
        sleeping = true;
        wakeEpoch.incrementAndGet();
        if (instance == this) instance = null;
        cancelAllRetries();
        if (lightsObserverRegistered && lightsObserver != null) {
            lightsObserverRegistered = false;
            try { getContentResolver().unregisterContentObserver(lightsObserver); }
            catch (RuntimeException ignored) { }
        }
        try { unregisterReceiver(cmdRx); } catch (IllegalArgumentException ignored) { }
        aidlCallbacks.kill();
        // Never perform blocking network I/O on main thread during onDestroy; close handles directly.
        DetachedSession d = detachState(false);
        if (zbtClient != null) zbtClient.stop();
        if (wifiBootstrap != null) wifiBootstrap.reset();
        closeQuietly(d.server);
        if (d.session != null) d.session.close();
        videoDecoder.release();
        stopMetaClient();
        releaseMediaSession();
        if (softAp != null) softAp.stop(false);
        if (metadataServer != null) metadataServer.stop();
        retryExec.shutdownNow();
        // Detached sessions may still own a socket, audio writer and ping executor.
        // Drain their cleanup. postSession skips pending starts after destruction.
        sessionExec.shutdown();
        zbtTxExec.shutdownNow();
        controlExec.shutdownNow();
        touchExec.shutdownNow();
        exec.shutdownNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return aidlBinder;
    }

    private void reconnectFastForConfig() {
        SoftApController.ApInfo ap;
        AaSession oldSess;
        ServerSocket oldSrv;
        long gen = 0L;
        synchronized (stateLock) {
            ap = activeAp;
            oldSess = activeSession;
            if (ap != null && oldSess != null) {
                gen = attemptSeq.incrementAndGet();
                activeSession = null;
                oldSrv = tcpServer;
                tcpServer = null;
                connectingAttempt = true;
                currentState = "connecting";
                currentStage = "tcp_wait";
                lastError = "";
            } else {
                ap = null;
                oldSess = null;
                oldSrv = null;
            }
        }
        if (ap != null) {
            Log.i(TAG, "reconnectFastForConfig density=" + density + " driverPos=" + driverPos
                    + " res=" + videoRes + " fps=" + videoFps);
            runFastConfigReconnect(gen, ap, oldSess, oldSrv);
            return;
        }
        // The session was detached before this config update ran.
    }

    private void runFastConfigReconnect(long gen, SoftApController.ApInfo ap, AaSession oldSess, ServerSocket oldSrv) {
        emitState();
        if (wifiBootstrap != null) wifiBootstrap.reset();
        closeQuietly(oldSrv);
        if (oldSess != null) {
            oldSess.requestShutdown();
            oldSess.close();
        }
        videoDecoder.resetSession();
        try {
            ServerSocket srv = openTcpServerWithRetry();
            synchronized (stateLock) {
                if (attemptSeq.get() != gen) {
                    closeQuietly(srv);
                    return;
                }
                tcpServer = srv;
            }
            wifiBootstrap.start(ap);
            acceptAndStartSession(gen, srv);
        } catch (Exception e) {
            if (attemptSeq.get() != gen) return;
            Log.w(TAG, "reconnectFastForConfig failed: " + e.getMessage());
            lastError = e instanceof SocketTimeoutException ? "tcp_timeout" : "session_failed";
            teardownSessionBlocking(true, false);
        }
    }

    private void proactiveAutoConnect(long epoch) {
        long gen = attemptSeq.get();
        if (destroyed || sleeping || wakeEpoch.get() != epoch || (!autoConnect && !manualConnectPending)
                || suppressAutoReconnectForBtSession || phoneLockedMode || activeSession != null || connectingAttempt) {
            return;
        }
        if (btAaConnected && zbtClient != null && zbtClient.isConnected()) {
            startWirelessSession(gen);
            return;
        }
        if (zbtClient != null) {
            postZbt(() -> { if (zbtClient != null) zbtClient.rearm(true); });
        }
        long now = elapsedMs();
        int btState = BtConnector.getBtState(this);
        if (btState == 0 && (now - lastAutoBtWakeMs >= 5000L)) {
            lastAutoBtWakeMs = now;
            Log.i(TAG, "Auto-connect waking BT to reconnect last paired phone");
            reconnectIdlePhone(epoch);
        }
        // HFP often connects after we sample key_bt_state at boot.
        schedulePostWakeCheck(epoch);
    }

    private void schedulePostWakeCheck(long epoch) {
        synchronized (retryLock) {
            if (destroyed || sleeping || wakeEpoch.get() != epoch) return;
            // Repeated HFP status frames must not keep pushing the deadline out.
            if (postWakeCheckEpoch == epoch && postWakeCheckFuture != null && !postWakeCheckFuture.isDone()) return;
            postWakeCheckEpoch = epoch;
            if (postWakeCheckFuture != null) postWakeCheckFuture.cancel(false);
            // Re-query ZBT link info halfway before concluding the phone is locked.
            postWakeCheckFuture = retryExec.schedule(() -> {
                if (sleeping || wakeEpoch.get() != epoch || (!autoConnect && !manualConnectPending) || suppressAutoReconnectForBtSession
                        || activeSession != null || connectingAttempt || btAaConnected || phoneLockedMode) {
                    return;
                }
                if (zbtClient != null && zbtClient.isConnected()) {
                    postZbt(() -> { if (zbtClient != null) zbtClient.requestLinkInfo(); });
                }
                synchronized (retryLock) {
                    if (destroyed || sleeping || wakeEpoch.get() != epoch) return;
                    postWakeCheckFuture = retryExec.schedule(() -> {
                        if (!destroyed && !sleeping && wakeEpoch.get() == epoch && (autoConnect || manualConnectPending)
                                && !suppressAutoReconnectForBtSession
                                && activeSession == null && !connectingAttempt
                                && !btAaConnected && !phoneLockedMode
                                && zbtClient != null && zbtClient.isConnected()
                                && BtConnector.getBtState(AaService.this) >= 2) {
                            postSession(() -> enterPhoneLockedState(
                                    "HFP connected on wake without AA RFCOMM", true));
                        }
                    }, POST_WAKE_LOCKED_CHECK_MS / 2L, TimeUnit.MILLISECONDS);
                }
            }, POST_WAKE_LOCKED_CHECK_MS / 2L, TimeUnit.MILLISECONDS);
        }
    }

    private void startWirelessSession(long expectedGen) {
        long gen;
        synchronized (stateLock) {
            if (destroyed || sleeping || attemptSeq.get() != expectedGen || suppressAutoReconnectForBtSession
                    || (!autoConnect && !manualConnectPending) || activeSession != null || connectingAttempt) {
                Log.i(TAG, "startWirelessSession skipped (sleeping=" + sleeping
                        + " activeSess=" + (activeSession != null)
                        + " connecting=" + connectingAttempt + ")");
                return;
            }
            connectingAttempt = true;
            gen = attemptSeq.incrementAndGet();
            lastSleepOffset = currentSleepOffset();
            currentState = "connecting";
            currentStage = "softap";
            lastError = "";
        }
        Log.i(TAG, "startWirelessSession gen=" + gen);
        emitState();

        try {
            // Start RFCOMM version negotiation in parallel with SoftAP startup.
            wifiBootstrap.prepareForSession();
            SoftApController.ApInfo ap = softAp.startBlocking(10_000L, () -> attemptSeq.get() == gen && !destroyed);
            if (attemptSeq.get() != gen) {
                Log.i(TAG, "startWirelessSession gen=" + gen + " cancelled during SoftAP");
                if (ap != null) softAp.stop(false);
                return;
            }
            if (ap == null) {
                if (wifiBootstrap != null) wifiBootstrap.reset();
                softAp.stop(true);
                synchronized (stateLock) {
                    if (attemptSeq.get() == gen) {
                        connectingAttempt = false;
                        manualConnectPending = false;
                        currentState = "";
                        currentStage = "idle";
                        lastError = "softap_failed";
                    }
                }
                emitState();
                return;
            }

            ServerSocket srv = openTcpServerWithRetry();
            synchronized (stateLock) {
                if (attemptSeq.get() != gen) {
                    closeQuietly(srv);
                    softAp.stop(false);
                    return;
                }
                activeAp = ap;
                tcpServer = srv;
                currentStage = "tcp_wait";
            }
            emitState();
            wifiBootstrap.start(ap);
            acceptAndStartSession(gen, srv);
        } catch (NoRfcommResponseException e) {
            if (attemptSeq.get() != gen) return;
            if (!btAaConnected && BtConnector.getBtState(this) < 2) {
                Log.i(TAG, "startWirelessSession gen=" + gen + ": BT disconnected during RFCOMM wait");
                manualConnectPending = false;
                teardownSessionBlocking(true, true);
                return;
            }
            Log.w(TAG, "startWirelessSession gen=" + gen + ": no RFCOMM reply from phone (likely locked after boot)");
            enterPhoneLockedState("No RFCOMM response", false);
        } catch (WifiJoinFailedException | SocketTimeoutException e) {
            if (attemptSeq.get() != gen) return;
            Log.w(TAG, "startWirelessSession timed out / wifi failed: " + e.getMessage());
            lastError = "tcp_timeout";
            teardownSessionBlocking(true, false);
            if (!scheduleTcpRetryIfEligible()) {
                manualConnectPending = false;
            }
        } catch (Exception e) {
            if (attemptSeq.get() != gen) {
                Log.i(TAG, "startWirelessSession gen=" + gen + " aborted");
                return;
            }
            Log.w(TAG, "startWirelessSession failed: " + e.getMessage());
            manualConnectPending = false;
            lastError = "session_failed";
            teardownSessionBlocking(true, false);
        }
    }

    private static ServerSocket openTcpServerWithRetry() throws IOException {
        BindException lastBind = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            ServerSocket srv = new ServerSocket();
            try {
                srv.setReuseAddress(true);
                srv.setReceiveBufferSize(256 * 1024);
                srv.bind(new InetSocketAddress(TCP_PORT));
                srv.setSoTimeout(TCP_ACCEPT_SLICE_MS);
                return srv;
            } catch (BindException be) {
                closeQuietly(srv);
                lastBind = be;
                try { Thread.sleep(150L); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw be;
                }
            } catch (IOException io) {
                closeQuietly(srv);
                throw io;
            }
        }
        throw lastBind != null ? lastBind : new BindException("Failed to bind :" + TCP_PORT);
    }

    private void acceptAndStartSession(long gen, ServerSocket srv) throws IOException {
        long acceptStartMs = elapsedMs();
        int rfcommResends = 0;
        Socket phoneSock = null;
        while (phoneSock == null) {
            if (attemptSeq.get() != gen) {
                closeQuietly(srv);
                return;
            }
            try {
                phoneSock = srv.accept();
            } catch (SocketTimeoutException sliceTimeout) {
                if (attemptSeq.get() != gen) {
                    closeQuietly(srv);
                    return;
                }
                long elapsed = elapsedMs() - acceptStartMs;
                long nextResendAt = 2_500L + (rfcommResends * 4_000L);
                if (rfcommResends < 3 && elapsed >= nextResendAt && wifiBootstrap != null) {
                    rfcommResends++;
                    if (wifiBootstrap.resendVersionRequestIfNoResponse()) {
                        Log.i(TAG, "Re-sent WifiVersionRequest #" + rfcommResends + " after " + elapsed + " ms silence");
                    }
                }
                if (elapsed >= NO_RFCOMM_FAST_FAIL_MS && wifiBootstrap != null && !wifiBootstrap.hasAnyRfcommResponse()) {
                    closeQuietly(srv);
                    throw new NoRfcommResponseException();
                }
                if (wifiBootstrap != null && wifiBootstrap.hasWifiJoinFailed() && elapsed >= 6000L) {
                    closeQuietly(srv);
                    throw new WifiJoinFailedException(wifiBootstrap.getConnectStatus());
                }
                if (elapsed >= TCP_ACCEPT_TIMEOUT_MS) {
                    closeQuietly(srv);
                    throw sliceTimeout;
                }
            }
        }
        closeQuietly(srv);
        synchronized (stateLock) {
            if (tcpServer == srv) tcpServer = null;
            if (attemptSeq.get() != gen) {
                closeQuietly(phoneSock);
                return;
            }
            currentStage = "tls";
        }
        AaSession session;
        try {
            Log.i(TAG, "Phone connected on TCP :" + TCP_PORT + " (gen=" + gen + ")");
            emitState();
            zbtClient.setPhoneLinkState(true);
            zbtClient.setA2dpEnabled(false);
            session = createSession(new AaTransport(phoneSock));
        } catch (IOException | RuntimeException e) {
            closeQuietly(phoneSock);
            throw e;
        }

        synchronized (stateLock) {
            if (!destroyed && attemptSeq.get() == gen) {
                activeSession = session;
                connectingAttempt = false;
                syncVideoFocus();
                exec.execute(session::run);
                return;
            }
        }
        session.close();
    }

    private AaSession createSession(AaTransport transport) {
        final int w = dev.hizpo.aa.protocol.ServiceDiscovery.videoWidth(videoRes);
        final int h = dev.hizpo.aa.protocol.ServiceDiscovery.videoHeight(videoRes);
        final AaSession[] holder = new AaSession[1];
        AaSession session = new AaSession(this, transport, metadataServer, localBtMac,
                nightMode, density, driverPos, videoRes, videoFps, new AaSession.Callbacks() {
            @Override public void onSessionReady() {
                if (activeSession != holder[0]) return;
                synchronized (stateLock) {
                    if (activeSession != holder[0]) return;
                    currentState = "auto_wireless";
                    currentStage = "ready";
                    lastError = "";
                    manualConnectPending = false;
                    phoneLockedMode = false;
                    phoneLockedHadBtAa = false;
                    unlockRetryAttempt = 0;
                    tcpRetryCount = 0;
                }
                syncVideoFocus();
                emitState();
            }

            @Override public void onSessionEnded(String reason) {
                if (activeSession != holder[0]) return;
                boolean wasReady = holder[0].isSessionReady();
                Log.i(TAG, "Active session ended (" + reason + " ready=" + wasReady + ") -> teardown");
                postSession(() -> {
                    if (activeSession != holder[0]) return;
                    if (!wasReady && "phone shutdown".equals(reason)) {
                        enterPhoneLockedState("Phone ended session during handshake", false);
                        return;
                    }
                    if (!wasReady) {
                        lastError = "session_failed";
                        manualConnectPending = false;
                    }
                    teardownSessionBlocking(true, wasReady);
                });
            }

            @Override public void onExitToHome() {
                if (activeSession != holder[0]) return;
                uiVisible = false;
                emitState();
                notifyExitToHome();
                ProjectionActivity.exitToHome(AaService.this);
            }

            @Override public void onVideoConfig(byte[] configData) {
                if (activeSession != holder[0]) return;
                videoDecoder.onConfig(configData, w, h);
            }

            @Override public void onVideoFrame(byte[] nalData, int offset, int length, long timestampUs) {
                if (activeSession != holder[0]) return;
                videoDecoder.onFrameOwned(nalData, offset, length, timestampUs);
                if (uiVisible && surfaceReady) {
                    ProjectionActivity.notifyVideoFrameReady();
                }
            }

            @Override public void onVideoStopped() {
                if (activeSession != holder[0]) return;
                videoDecoder.onStreamStopped();
            }

            @Override public void onMicState(boolean active, float level) {
                if (activeSession != holder[0]) return;
                notifyMicState(active, level);
            }

            @Override public void onAudioSpectrum(float[] bands) {
                if (activeSession != holder[0]) return;
                onAaAudioSpectrum(bands);
                notifyAudioSpectrum(bands);
            }
        });
        holder[0] = session;
        return session;
    }

    private void enterPhoneLockedState(String reason, boolean requireNoActiveAttempt) {
        if (destroyed || sleeping || suppressAutoReconnectForBtSession) return;
        if (requireNoActiveAttempt && (activeSession != null || connectingAttempt || btAaConnected
                || phoneLockedMode || (!manualConnectPending && !autoConnect))) return;
        boolean hasBtAa = btAaConnected;
        int btState = BtConnector.getBtState(this);
        if (!hasBtAa && btState < 2) {
            manualConnectPending = false;
            teardownSessionBlocking(true, true);
            return;
        }
        Log.i(TAG, "Entering phone_locked wait state: " + reason + " (hadBtAa=" + hasBtAa + ")");
        synchronized (stateLock) {
            if (activeSession != null && activeSession.isSessionReady()) return;
            if (requireNoActiveAttempt && (activeSession != null || connectingAttempt || btAaConnected)) return;
            phoneLockedMode = true;
            phoneLockedHadBtAa = hasBtAa;
            if (currentPhone.isEmpty()) {
                currentPhone = BtConnector.getConnectedPhoneName(this);
            }
            currentStage = "phone_locked";
            lastError = ERR_PHONE_LOCKED;
        }
        teardownSessionBlocking(true, false);
        scheduleUnlockProbe();
    }

    private void exitPhoneLockedToIdle() {
        phoneLockedMode = false;
        phoneLockedHadBtAa = false;
        manualConnectPending = false;
        unlockRetryAttempt = 0;
        cancelAllRetries();
        synchronized (stateLock) {
            if (activeSession == null && !connectingAttempt && "phone_locked".equals(currentStage)) {
                currentState = "";
                currentStage = "idle";
                lastError = "";
                currentPhone = "";
            }
        }
        emitState();
    }

    private void scheduleUnlockProbe() {
        if (sleeping || !phoneLockedMode || (!autoConnect && !manualConnectPending) || suppressAutoReconnectForBtSession) return;
        int attempt = unlockRetryAttempt;
        long delayMs = unlockProbeDelayMs(attempt);
        synchronized (retryLock) {
            if (destroyed || sleeping || !phoneLockedMode) return;
            unlockRetryAttempt = Math.min(FAST_UNLOCK_PROBES, attempt + 1);
            long gen = attemptSeq.get();
            if (retryFuture != null) retryFuture.cancel(false);
            retryFuture = retryExec.schedule(() -> {
                if (attemptSeq.get() == gen) runUnlockProbeTick();
            }, delayMs, TimeUnit.MILLISECONDS);
        }
    }

    static long unlockProbeDelayMs(int attempt) {
        // Keep listening for late unlocks without cycling the hotspot.
        return attempt >= FAST_UNLOCK_PROBES ? 15_000L
                : UNLOCK_BACKOFF_MS[Math.min(attempt, UNLOCK_BACKOFF_MS.length - 1)];
    }

    private void runUnlockProbeTick() {
        if (sleeping || !phoneLockedMode || (!autoConnect && !manualConnectPending) || suppressAutoReconnectForBtSession
                || activeSession != null || connectingAttempt) {
            return;
        }
        int btState = BtConnector.getBtState(this);
        if (btState == 0 && !btAaConnected) {
            exitPhoneLockedToIdle();
            return;
        }
        if (zbtClient != null) {
            if (!zbtClient.isConnected() || !zbtClient.isResponsive(4000L)) {
                zbtClient.forceReconnect();
            } else if (!btAaConnected) {
                postZbt(() -> { if (zbtClient != null) zbtClient.rearm(true); });
            } else if (wifiBootstrap != null) {
                if (wifiBootstrap.hasPendingHandshake()) {
                    Log.i(TAG, "Pending RFCOMM handshake detected during unlock probe -> starting wireless session");
                    phoneLockedMode = false;
                    phoneLockedHadBtAa = false;
                    unlockRetryAttempt = 0;
                    cancelAllRetries();
                    queueWirelessSession();
                    return;
                }
                postZbt(() -> {
                    if (!phoneLockedMode || !btAaConnected) return;
                    // A locked phone can ignore RFCOMM. Probe the bridge separately
                    // so a dead localhost connection is detected on the next tick.
                    zbtClient.requestLinkInfo();
                    wifiBootstrap.sendProbeIfIdle();
                });
            }
        }
        scheduleUnlockProbe();
    }

    private boolean scheduleTcpRetryIfEligible() {
        if (sleeping || (!autoConnect && !manualConnectPending) || suppressAutoReconnectForBtSession
                || tcpRetryCount >= 2 || (!btAaConnected && BtConnector.getBtState(this) < 2)) {
            return false;
        }
        tcpRetryCount++;
        long delayMs = 5_000L * tcpRetryCount;
        final long epoch = wakeEpoch.get();
        Log.i(TAG, "Scheduling AA retry #" + tcpRetryCount + " in " + delayMs + " ms");
        synchronized (retryLock) {
            if (destroyed || sleeping || wakeEpoch.get() != epoch) return false;
            if (retryFuture != null) retryFuture.cancel(false);
            retryFuture = retryExec.schedule(() -> {
                if (!sleeping && wakeEpoch.get() == epoch && activeSession == null && !connectingAttempt
                        && !suppressAutoReconnectForBtSession && (autoConnect || manualConnectPending)) {
                    if (btAaConnected && zbtClient != null && zbtClient.isConnected()) {
                        queueWirelessSession();
                    } else {
                        postSession(() -> proactiveAutoConnect(epoch));
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        }
        return true;
    }

    private static final class DetachedSession {
        final AaSession session;
        final ServerSocket server;
        final boolean wasActive;
        final boolean wasUiVisible;

        DetachedSession(AaSession session, ServerSocket server, boolean wasActive, boolean wasUiVisible) {
            this.session = session;
            this.server = server;
            this.wasActive = wasActive;
            this.wasUiVisible = wasUiVisible;
        }
    }

    private DetachedSession detachState(boolean clearError) {
        synchronized (stateLock) {
            attemptSeq.incrementAndGet();
            if (softAp != null && connectingAttempt) softAp.cancelStart();
            boolean wasActive = activeSession != null || tcpServer != null || connectingAttempt || !currentState.isEmpty();
            boolean wasUiVisible = uiVisible;
            AaSession oldSession = activeSession;
            ServerSocket oldServer = tcpServer;
            activeSession = null;
            tcpServer = null;
            activeAp = null;
            connectingAttempt = false;
            currentState = "";
            if (!phoneLockedMode) {
                currentStage = "idle";
            }
            uiVisible = false;
            if (clearError) lastError = "";
            closeQuietly(oldServer);
            return new DetachedSession(oldSession, oldServer, wasActive, wasUiVisible);
        }
    }

    private void finishCleanup(DetachedSession d, boolean restoreWifi) {
        if (destroyed) {
            if (d.session != null) d.session.close();
            return;
        }
        if (wifiBootstrap != null) wifiBootstrap.reset();
        closeQuietly(d.server);
        if (d.session != null) {
            d.session.requestShutdown();
            d.session.close();
        }
        videoDecoder.resetSession();
        resetAaMediaState();
        if (zbtClient != null && (d.wasActive || btAaConnected)) {
            zbtClient.setPhoneLinkState(false);
            zbtClient.setA2dpEnabled(true);
        }
        if (softAp != null && (d.wasActive || softAp.isActive())) {
            softAp.stop(restoreWifi);
        }
        emitState();
        if (d.wasUiVisible) {
            notifyExitToHome();
            ProjectionActivity.exitToHome(this);
        }
    }

    private void teardownSessionAsync(boolean restoreWifi, boolean clearError) {
        DetachedSession d;
        synchronized (stateLock) {
            if (destroyed) return;
            d = detachState(clearError);
            sessionExec.execute(() -> finishCleanup(new DetachedSession(d.session, d.server, d.wasActive, false), restoreWifi));
        }
        emitState();
        if (d.wasUiVisible) {
            notifyExitToHome();
            ProjectionActivity.exitToHome(this);
        }
    }

    private void teardownSessionBlocking(boolean restoreWifi, boolean clearError) {
        DetachedSession d = detachState(clearError);
        finishCleanup(d, restoreWifi);
    }

    private static void closeQuietly(ServerSocket s) {
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private void notifyExitToHome() {
        synchronized (aidlCallbacks) {
            int n = aidlCallbacks.beginBroadcast();
            for (int idx = 0; idx < n; idx++) {
                try { aidlCallbacks.getBroadcastItem(idx).onExitToHome(); }
                catch (android.os.RemoteException ignored) { }
            }
            aidlCallbacks.finishBroadcast();
        }
    }

    private void notifyMicState(boolean active, float level) {
        synchronized (aidlCallbacks) {
            int n = aidlCallbacks.beginBroadcast();
            for (int idx = 0; idx < n; idx++) {
                try { aidlCallbacks.getBroadcastItem(idx).onMicStateChanged(active, level); }
                catch (android.os.RemoteException ignored) { }
            }
            aidlCallbacks.finishBroadcast();
        }
    }

    private void notifyAudioSpectrum(float[] bands) {
        synchronized (aidlCallbacks) {
            int n = aidlCallbacks.beginBroadcast();
            for (int idx = 0; idx < n; idx++) {
                try { aidlCallbacks.getBroadcastItem(idx).onAudioSpectrum(bands); }
                catch (android.os.RemoteException ignored) { }
            }
            aidlCallbacks.finishBroadcast();
        }
    }

    private void emitState() {
        String btName = !localBtName.isEmpty() ? localBtName
                : (zbtClient != null ? zbtClient.getLocalName() : "");
        String safeBt = btName != null ? btName : "";
        String st = currentState;
        String stg = currentStage;
        String err = lastError;
        String ph = currentPhone;
        boolean vis = uiVisible;
        synchronized (aidlCallbacks) {
            int n = aidlCallbacks.beginBroadcast();
            for (int idx = 0; idx < n; idx++) {
                try {
                    aidlCallbacks.getBroadcastItem(idx).onStateChanged(st, stg, err, safeBt, ph, vis);
                } catch (android.os.RemoteException ignored) { }
            }
            aidlCallbacks.finishBroadcast();
        }
        sendStateBroadcast(st, stg, err, safeBt, ph, vis);
    }

    private void broadcastStateOnly() {
        String btName = !localBtName.isEmpty() ? localBtName
                : (zbtClient != null ? zbtClient.getLocalName() : "");
        String safeBt = btName != null ? btName : "";
        sendStateBroadcast(currentState, currentStage, lastError, safeBt, currentPhone, uiVisible);
    }

    private void sendStateBroadcast(String st, String stg, String err, String safeBt, String ph, boolean vis) {
        Intent i = new Intent(ACTION_STATE)
                .setPackage("dev.hizpo.launcher")
                .putExtra("state", st)
                .putExtra("stage", stg)
                .putExtra("error", err)
                .putExtra("localBtName", safeBt)
                .putExtra("uiVisible", vis ? 1 : 0)
                .putExtra("phoneName", ph);
        sendBroadcast(i);
    }

    private void startForegroundNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, "206 AA Receiver", NotificationManager.IMPORTANCE_LOW));
        }
        Notification n = buildIdleNotification();
        startForeground(1, n);
    }

    private Notification buildIdleNotification() {
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("206 Android Auto")
                .setContentText("Ready")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .build();
    }

    static boolean readIllStateExtra(Intent intent) {
        Bundle extras = intent != null ? intent.getExtras() : null;
        return extras != null && parseIllStateValue(extras.get("extra_ill_state"));
    }

    static boolean parseIllStateValue(Object v) {
        return v != null && ("1".equals(String.valueOf(v)) || Boolean.TRUE.equals(v));
    }

    private void refreshNightModeFromSettingsAsync(String source) {
        if (destroyed) return;
        try {
            controlExec.execute(() -> {
                if (destroyed) return;
                try {
                    boolean night = Settings.System.getInt(getContentResolver(), "high_beam_state", 0) != 0;
                    applyNightMode(night, source, true);
                } catch (RuntimeException ignored) { }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private void applyNightMode(boolean night, String source) {
        applyNightMode(night, source, false);
    }

    private void applyNightMode(boolean night, String source, boolean onControlThread) {
        if (destroyed) return;
        synchronized (nightLock) {
            boolean changed = nightMode != night;
            nightMode = night;
            if (changed) {
                Log.i(TAG, "Night mode -> " + night + " (" + source + ")");
            }
        }
        Runnable push = () -> {
            if (destroyed) return;
            AaSession sess = activeSession;
            if (sess != null) sess.setNightMode(night);
        };
        if (onControlThread) {
            push.run();
        } else {
            try {
                controlExec.execute(push);
            } catch (java.util.concurrent.RejectedExecutionException ignored) { }
        }
    }

    static int normalizeKeyCode(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_VOICE_ASSIST || keyCode == 1500) {
            return KeyEvent.KEYCODE_SEARCH;
        }
        return keyCode;
    }

    private void initMediaSession() {
        try {
            MediaSession session = new MediaSession(this, "206-aa-media");
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            Intent openIntent = new Intent(this, ProjectionActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);
            session.setSessionActivity(pi);
            session.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() {
                    dispatchSessionMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
                }

                @Override public void onPause() {
                    dispatchSessionMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                }

                @Override public void onSkipToNext() {
                    dispatchSessionMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
                }

                @Override public void onSkipToPrevious() {
                    dispatchSessionMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                }

                @Override public void onStop() {
                    dispatchSessionMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                }
            });
            mediaSession = session;
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to create AA MediaSession: " + e.getMessage());
        }
    }

    private void dispatchSessionMediaKey(int keyCode) {
        if (destroyed) return;
        controlExec.execute(() -> {
            AaSession sess = activeSession;
            if (sess != null) sess.sendMediaKey(keyCode);
        });
    }

    private void releaseMediaSession() {
        MediaSession session = mediaSession;
        mediaSession = null;
        if (session != null) {
            try { session.setActive(false); } catch (RuntimeException ignored) { }
            try { session.release(); } catch (RuntimeException ignored) { }
        }
    }

    private void startMetaClient() {
        if (metaClientThread != null) return;
        Thread t = new Thread(this::metaClientLoop, "206AaMetaBridge");
        t.setDaemon(true);
        metaClientThread = t;
        t.start();
    }

    private void stopMetaClient() {
        Thread t = metaClientThread;
        metaClientThread = null;
        Socket s = metaClientSocket;
        metaClientSocket = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (t != null) t.interrupt();
    }

    private void metaClientLoop() {
        byte[] hdr = new byte[8];
        ByteBuffer hdrBuf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        while (!destroyed && metaClientThread == Thread.currentThread()) {
            Socket s = null;
            try {
                s = new Socket();
                metaClientSocket = s;
                s.connect(new InetSocketAddress("127.0.0.1", MetadataServer.PORT), 1500);
                InputStream in = s.getInputStream();
                while (!destroyed && metaClientThread == Thread.currentThread()) {
                    readFully(in, hdr, 8);
                    hdrBuf.clear();
                    int type = hdrBuf.getInt();
                    int len = hdrBuf.getInt();
                    if (len < 0 || len > 262_144) break;
                    byte[] payload = new byte[len];
                    if (len > 0) readFully(in, payload, len);
                    if (type == 4) handleAaMediaStatus(payload);
                    else if (type == 5) handleAaMediaMeta(payload);
                }
            } catch (IOException | RuntimeException ignored) {
            } finally {
                if (metaClientSocket == s) metaClientSocket = null;
                closeQuietly(s);
            }
            if (destroyed || metaClientThread != Thread.currentThread()) break;
            try {
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private static void readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }

    private void handleAaMediaStatus(byte[] data) {
        ProtoWire.Reader r = new ProtoWire.Reader(data);
        boolean seenState = false;
        boolean playing = false;
        String src = null;
        long posMs = -1L;
        while (r.hasRemaining()) {
            int tag = r.readTag();
            int f = tag >>> 3, w = tag & 7;
            if (f == 1 && w == ProtoWire.WIRE_VARINT) {
                playing = r.readVarint() == 2L;
                seenState = true;
            } else if (f == 2 && w == ProtoWire.WIRE_LEN) {
                src = r.readString();
            } else if (f == 3 && w == ProtoWire.WIRE_VARINT) {
                posMs = Math.max(0L, r.readVarint()) * 1000L;
            } else if (!r.skip(w)) {
                break;
            }
        }
        synchronized (aaMediaLock) {
            long now = elapsedMs();
            if (seenState) {
                aaMediaHasStatus = true;
                if (aaMediaPlaying && aaMediaUpdatedMs > 0L) {
                    long delta = Math.max(0L, Math.min(60_000L, now - aaMediaUpdatedMs));
                    aaMediaPositionMs += delta;
                }
                aaMediaPlaying = playing;
                aaMediaUpdatedMs = now;
            }
            if (src != null) aaMediaSource = src;
            if (posMs >= 0L) {
                aaMediaPositionMs = posMs;
                aaMediaUpdatedMs = now;
            }
            syncMediaSessionLocked();
        }
    }

    private void handleAaMediaMeta(byte[] data) {
        ProtoWire.Reader r = new ProtoWire.Reader(data);
        String song = "", artist = "";
        byte[] art = null;
        long durMs = 0L;
        while (r.hasRemaining()) {
            int tag = r.readTag();
            int f = tag >>> 3, w = tag & 7;
            if (f == 1 && w == ProtoWire.WIRE_LEN) song = r.readString();
            else if (f == 2 && w == ProtoWire.WIRE_LEN) artist = r.readString();
            else if (f == 4 && w == ProtoWire.WIRE_LEN) art = r.readBytes();
            else if (f == 6 && w == ProtoWire.WIRE_VARINT) durMs = Math.max(0L, r.readVarint()) * 1000L;
            else if (!r.skip(w)) break;
        }
        if (song.isEmpty()) return;
        Bitmap decodedArt = null;
        int artHash = 0;
        if (art != null && art.length > 0) {
            artHash = Arrays.hashCode(art);
            synchronized (aaMediaLock) {
                if (artHash == aaMediaArtHash && aaMediaArt != null && !aaMediaArt.isRecycled()) {
                    decodedArt = aaMediaArt;
                }
            }
            if (decodedArt == null) {
                decodedArt = decodeScaledArt(art, 160);
            }
        }
        synchronized (aaMediaLock) {
            if (!song.equals(aaMediaSong)) {
                aaMediaPositionMs = 0L;
                aaMediaUpdatedMs = elapsedMs();
            }
            aaMediaSong = song;
            aaMediaArtist = artist;
            aaMediaDurationMs = durMs;
            aaMediaArt = decodedArt;
            aaMediaArtHash = artHash;
            syncMediaSessionLocked();
        }
    }

    private void onAaAudioSpectrum(float[] bands) {
        if (bands == null) return;
        float peak = 0f;
        for (float b : bands) {
            if (b > peak) peak = b;
        }
        if (peak <= 0.004f) return;
        long now = elapsedMs();
        boolean scheduleIdleCheck = false;
        synchronized (aaMediaLock) {
            lastAudioSpectrumMs = now;
            if (!aaMediaHasStatus) {
                if (!aaMediaPlaying) {
                    aaMediaPlaying = true;
                    aaMediaUpdatedMs = now;
                    syncMediaSessionLocked();
                }
                scheduleIdleCheck = true;
            }
        }
        if (scheduleIdleCheck && !destroyed) {
            synchronized (retryLock) {
                if (aaAudioIdleFuture == null || aaAudioIdleFuture.isDone()) {
                    aaAudioIdleFuture = retryExec.schedule(this::checkAaAudioIdle, 3200L, TimeUnit.MILLISECONDS);
                }
            }
        }
    }

    private void checkAaAudioIdle() {
        synchronized (aaMediaLock) {
            if (aaMediaHasStatus || !aaMediaPlaying) return;
            if (elapsedMs() - lastAudioSpectrumMs >= 3000L) {
                aaMediaPlaying = false;
                syncMediaSessionLocked();
                return;
            }
        }
        if (!destroyed) {
            synchronized (retryLock) {
                aaAudioIdleFuture = retryExec.schedule(this::checkAaAudioIdle, 1500L, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void resetAaMediaState() {
        synchronized (retryLock) {
            if (aaAudioIdleFuture != null) {
                aaAudioIdleFuture.cancel(false);
                aaAudioIdleFuture = null;
            }
        }
        synchronized (aaMediaLock) {
            aaMediaPlaying = false;
            aaMediaHasStatus = false;
            aaMediaSong = "";
            aaMediaArtist = "";
            aaMediaSource = "";
            aaMediaDurationMs = 0L;
            aaMediaPositionMs = 0L;
            aaMediaUpdatedMs = 0L;
            aaMediaArt = null;
            aaMediaArtHash = 0;
            lastAudioSpectrumMs = 0L;
            syncMediaSessionLocked();
        }
    }

    private void syncMediaSessionLocked() {
        MediaSession session = mediaSession;
        if (session == null) return;
        boolean hasSession = activeSession != null;
        boolean active = hasSession && !aaMediaSong.isEmpty();
        if (!active) {
            try {
                session.setPlaybackState(new PlaybackState.Builder()
                        .setState(PlaybackState.STATE_NONE, 0L, 0f)
                        .build());
                session.setActive(false);
            } catch (RuntimeException ignored) { }
            if (aaNotifMediaMode) {
                aaNotifMediaMode = false;
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null) nm.notify(1, buildIdleNotification());
            }
            return;
        }
        String title = !aaMediaSong.isEmpty() ? aaMediaSong : "Android Auto";
        String artist = !aaMediaArtist.isEmpty() ? aaMediaArtist
                : (!aaMediaSource.isEmpty() ? aaMediaSource : "Streaming audio");
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, aaMediaDurationMs);
        if (aaMediaArt != null && !aaMediaArt.isRecycled()) {
            meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, aaMediaArt);
        }
        Bundle extras = new Bundle();
        if (!aaMediaSource.isEmpty()) extras.putString("aaApp", aaMediaSource);
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_STOP;
        int st = aaMediaPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
        float speed = aaMediaPlaying ? 1f : 0f;
        try {
            session.setExtras(extras);
            session.setMetadata(meta.build());
            session.setPlaybackState(new PlaybackState.Builder()
                    .setActions(actions)
                    .setState(st, aaMediaPositionMs, speed, aaMediaUpdatedMs > 0L ? aaMediaUpdatedMs : elapsedMs())
                    .build());
            if (!session.isActive()) session.setActive(true);
        } catch (RuntimeException ignored) { }

        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            aaNotifMediaMode = true;
            Notification.Builder nb = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(artist)
                    .setSubText(aaMediaSource)
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setOngoing(aaMediaPlaying)
                    .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()));
            if (aaMediaArt != null && !aaMediaArt.isRecycled()) nb.setLargeIcon(aaMediaArt);
            try {
                nm.notify(1, nb.build());
            } catch (RuntimeException ignored) { }
        }
    }

    private static Bitmap decodeScaledArt(byte[] bytes, int maxPx) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            int side = Math.max(o.outWidth, o.outHeight), sample = 1;
            while (side / (sample * 2) >= maxPx * 2) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            Bitmap full = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            if (full == null) return null;
            float k = maxPx / (float) Math.max(full.getWidth(), full.getHeight());
            if (k >= 1f) return full;
            Bitmap scaled = Bitmap.createScaledBitmap(full,
                    Math.max(1, Math.round(full.getWidth() * k)),
                    Math.max(1, Math.round(full.getHeight() * k)), true);
            if (scaled != full) full.recycle();
            return scaled;
        } catch (RuntimeException | OutOfMemoryError ignored) {
            return null;
        }
    }
}
