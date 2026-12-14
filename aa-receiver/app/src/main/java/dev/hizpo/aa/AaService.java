package dev.hizpo.aa;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import dev.hizpo.aa.ipc.IAaCallback;
import dev.hizpo.aa.ipc.IAaReceiver;
import dev.hizpo.aa.ipc.MetadataServer;
import dev.hizpo.aa.protocol.AaSession;
import dev.hizpo.aa.protocol.VideoDecoder;
import dev.hizpo.aa.transport.AaTransport;
import dev.hizpo.aa.zbt.AaWifiBootstrap;
import dev.hizpo.aa.zbt.SoftApController;
import dev.hizpo.aa.zbt.ZbtClient;

/**
 * Foreground service owning the Android Auto receiver lifecycle, gocsdk_8800 :3152 bridge,
 * SoftAP bootstrap, AAP v2 session, and 127.0.0.1:1555 metadata server.
 */
public final class AaService extends Service {
    private static final String TAG = "206AaService";
    private static final int TCP_PORT = 5277;
    private static final int TCP_ACCEPT_TIMEOUT_MS = 25_000;
    private static final long SESSION_STALE_MS = 15_000L;
    private static final String CHANNEL_ID = "aa_service";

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
    private static final String ACTION_AUTO_SLEEP_WAKE = "com.nwd.ACTION_AUTO_SLEEP_WAKE_STATE";

    private static volatile AaService instance;

    private final Object stateLock = new Object();
    private final AtomicLong attemptSeq = new AtomicLong();
    private final ExecutorService exec = Executors.newCachedThreadPool();
    private final ExecutorService controlExec = Executors.newSingleThreadExecutor();
    private final ExecutorService touchExec = Executors.newSingleThreadExecutor();
    private final VideoDecoder videoDecoder = new VideoDecoder();
    private MetadataServer metadataServer;
    private ZbtClient zbtClient;
    private SoftApController softAp;
    private AaWifiBootstrap wifiBootstrap;
    private volatile ServerSocket tcpServer;
    private volatile AaSession activeSession;
    private volatile boolean connectingAttempt;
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
    private volatile long lastAutoWakeMs;
    private volatile long lastSleepOffset;
    private volatile boolean nightMode;
    private volatile int density = 220;
    private volatile int driverPos = 0;
    private volatile int videoRes = 2;
    private volatile int videoFps = 1;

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
        if (s != null && s.activeSession != null) {
            final android.view.MotionEvent copy = android.view.MotionEvent.obtain(ev);
            final AaSession sess = s.activeSession;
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
                    emitState();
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
                    boolean restoreWifi = intent.getBooleanExtra("restoreWifi", true);
                    teardownSessionAsync(restoreWifi, true);
                    break;
                }
                case ACTION_CONFIG: {
                    applyConfigExtras(intent);
                    if (intent.getBooleanExtra("applyNow", false) && activeSession != null) {
                        exec.execute(AaService.this::reconnectFastForConfig);
                    }
                    break;
                }
                case ACTION_NIGHT_MODE:
                    nightMode = intent.getBooleanExtra("night", false);
                    controlExec.execute(() -> {
                        AaSession sess = activeSession;
                        if (sess != null) sess.setNightMode(nightMode);
                    });
                    break;
                case ACTION_BACKCAR:
                    backcarActive = intent.getBooleanExtra("active", false);
                    syncVideoFocus();
                    break;
                case ACTION_MEDIA_KEY: {
                    final int keyCode = intent.getIntExtra("keyCode", 85);
                    controlExec.execute(() -> {
                        AaSession sess = activeSession;
                        if (sess != null) sess.sendMediaKey(keyCode);
                    });
                    break;
                }
                case ACTION_MCU_POWER_OFF:
                    onHeadUnitSleep("MCU power off");
                    break;
                case ACTION_MCU_STATE_CHANGE: {
                    byte mcu = intent.getByteExtra("extra_mcu_state", (byte) -1);
                    if (mcu == 3 || mcu == 0) {
                        onHeadUnitSleep("MCU state=" + mcu);
                    } else if (mcu == 1) {
                        onHeadUnitWake("MCU state=1", true);
                    }
                    break;
                }
                case ACTION_AUTO_SLEEP_WAKE: {
                    int s = intent.getIntExtra("extra_sleep_wake_state", -1);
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
                case Intent.ACTION_SHUTDOWN:
                    onHeadUnitSleep("shutdown");
                    break;
            }
        }
    };

    private static long currentSleepOffset() {
        return SystemClock.elapsedRealtime() - SystemClock.uptimeMillis();
    }

    private boolean checkDeepSleepJump() {
        long offset = currentSleepOffset();
        long delta = offset - lastSleepOffset;
        lastSleepOffset = offset;
        return delta > 3000L;
    }

    private boolean checkAndCleanStaleSession(boolean restoreWifi) {
        boolean slept = checkDeepSleepJump();
        AaSession sess = activeSession;
        boolean stale = sess != null && sess.isStale(SESSION_STALE_MS);
        boolean hasState = sess != null || connectingAttempt || !currentState.isEmpty();
        if ((slept && hasState) || stale) {
            Log.w(TAG, "Cleaning stale session (slept=" + slept + " stale=" + stale + ")");
            btAaConnected = false;
            manualConnectPending = false;
            suppressAutoReconnectForBtSession = false;
            teardownSessionAsync(restoreWifi, true);
            return true;
        }
        if (slept) {
            btAaConnected = false;
            manualConnectPending = false;
            suppressAutoReconnectForBtSession = false;
        }
        return false;
    }

    private void onHeadUnitSleep(String reason) {
        Log.i(TAG, "Head unit sleep (" + reason + ") -> tearing down AA session");
        btAaConnected = false;
        currentPhone = "";
        manualConnectPending = false;
        teardownSessionAsync(false, true);
    }

    private void onHeadUnitWake(String reason, boolean forceResetSession) {
        boolean slept = checkDeepSleepJump();
        AaSession sess = activeSession;
        boolean stale = sess != null && sess.isStale(SESSION_STALE_MS);
        Log.i(TAG, "Head unit wake (" + reason + " force=" + forceResetSession
                + " slept=" + slept + " stale=" + stale + ")");
        if (forceResetSession || slept || stale) {
            btAaConnected = false;
            manualConnectPending = false;
            suppressAutoReconnectForBtSession = false;
            teardownSessionAsync(false, true);
        } else {
            suppressAutoReconnectForBtSession = false;
        }
        if (autoConnect) exec.execute(this::proactiveAutoConnect);
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        lastSleepOffset = currentSleepOffset();
        android.content.SharedPreferences prefs = getSharedPreferences("aa_prefs", MODE_PRIVATE);
        autoConnect = prefs.getBoolean("autoConnect", true);
        density = prefs.getInt("density", 220);
        driverPos = prefs.getInt("driverPos", 0);
        videoRes = prefs.getInt("videoRes", 2);
        videoFps = prefs.getInt("videoFps", 1);
        nightMode = android.provider.Settings.System.getInt(
                getContentResolver(), "high_beam_state", 0) != 0;
        startForegroundNotification();
        videoDecoder.setOnKeyframeNeeded(() -> controlExec.execute(() -> {
            AaSession sess = activeSession;
            if (sess != null && uiVisible && surfaceReady && !backcarActive) {
                sess.requestVideoKeyframe();
            }
        }));
        metadataServer = new MetadataServer();
        metadataServer.start();
        softAp = new SoftApController(this);
        zbtClient = new ZbtClient(new ZbtClient.Listener() {
            @Override public void onZbtConnected() {
                if (activeSession == null && !connectingAttempt) {
                    zbtClient.setPhoneLinkState(false);
                    zbtClient.setA2dpEnabled(true);
                }
            }

            @Override public void onBtLinkChanged(boolean aaConnected, String localMac, String localName, String phoneMac, String phoneName) {
                btAaConnected = aaConnected;
                if (localMac != null && !localMac.isEmpty()) localBtMac = localMac;
                if (localName != null && !localName.isEmpty()) localBtName = localName;
                if (phoneName != null && !phoneName.isEmpty()) currentPhone = phoneName;
                if (!aaConnected) suppressAutoReconnectForBtSession = false;
                Log.i(TAG, "onBtLinkChanged aa=" + aaConnected + " auto=" + autoConnect
                        + " manual=" + manualConnectPending + " suppress=" + suppressAutoReconnectForBtSession
                        + " activeSess=" + (activeSession != null) + " connecting=" + connectingAttempt);
                if (aaConnected && ((autoConnect && !suppressAutoReconnectForBtSession) || manualConnectPending)
                        && activeSession == null && !connectingAttempt) {
                    manualConnectPending = false;
                    exec.execute(AaService.this::startWirelessSession);
                } else if (!aaConnected && activeSession == null && !connectingAttempt) {
                    currentPhone = "";
                    if ("bt_waking".equals(currentStage) || "connecting".equals(currentState)) {
                        synchronized (stateLock) {
                            if (activeSession == null && !connectingAttempt) {
                                currentState = "";
                                currentStage = "idle";
                            }
                        }
                    }
                    emitState();
                } else {
                    emitState();
                }
            }

            @Override public void onRfcommData(byte[] data) {
                if (wifiBootstrap != null) wifiBootstrap.onRfcommData(data);
            }
        });
        wifiBootstrap = new AaWifiBootstrap(zbtClient, TCP_PORT);
        zbtClient.start(autoConnect);

        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_CONNECT);
        f.addAction(ACTION_QUERY_STATE);
        f.addAction(ACTION_HIDE);
        f.addAction(ACTION_DISCONNECT);
        f.addAction(ACTION_CONFIG);
        f.addAction(ACTION_NIGHT_MODE);
        f.addAction(ACTION_BACKCAR);
        f.addAction(ACTION_MEDIA_KEY);
        f.addAction(ACTION_MCU_STATE_CHANGE);
        f.addAction(ACTION_MCU_POWER_OFF);
        f.addAction(ACTION_AUTO_SLEEP_WAKE);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SHUTDOWN);
        registerReceiver(cmdRx, f);

        // Emit clean idle state on service create/restart so launcher clears any stale state
        emitState();
    }

    private void applyConfigExtras(Intent intent) {
        if (intent == null) return;
        android.content.SharedPreferences.Editor ed = getSharedPreferences("aa_prefs", MODE_PRIVATE).edit();
        boolean prefsChanged = false;
        if (intent.hasExtra("autoConnect")) {
            final boolean en = intent.getBooleanExtra("autoConnect", true);
            autoConnect = en;
            ed.putBoolean("autoConnect", en);
            prefsChanged = true;
            if (zbtClient != null) exec.execute(() -> zbtClient.setEnabled(en));
            if (!en && currentState.isEmpty()) teardownSessionAsync(false, true);
        }
        int d = intent.getIntExtra("density", -1);
        if (d >= 120 && d <= 360) { density = d; ed.putInt("density", d); prefsChanged = true; }
        int dp = intent.getIntExtra("driverPos", -1);
        if (dp == 0 || dp == 1) { driverPos = dp; ed.putInt("driverPos", dp); prefsChanged = true; }
        int vr = intent.getIntExtra("videoRes", -1);
        if (vr >= 1 && vr <= 3) { videoRes = vr; ed.putInt("videoRes", vr); prefsChanged = true; }
        int vf = intent.getIntExtra("videoFps", -1);
        if (vf == 1 || vf == 2) { videoFps = vf; ed.putInt("videoFps", vf); prefsChanged = true; }
        if (intent.hasExtra("night")) nightMode = intent.getBooleanExtra("night", nightMode);
        if (prefsChanged) ed.apply();
    }

    private void handleConnectRequest() {
        checkAndCleanStaleSession(false);
        Log.i(TAG, "handleConnectRequest activeSess=" + (activeSession != null)
                + " connecting=" + connectingAttempt + " btAa=" + btAaConnected);
        if (activeSession != null || connectingAttempt) {
            emitState();
            return;
        }
        manualConnectPending = true;
        suppressAutoReconnectForBtSession = false;
        lastError = "";
        if (btAaConnected && zbtClient != null && zbtClient.isConnected()) {
            manualConnectPending = false;
            exec.execute(this::startWirelessSession);
        } else {
            synchronized (stateLock) {
                if (activeSession == null && !connectingAttempt) {
                    currentStage = "bt_waking";
                }
            }
            emitState();
            exec.execute(() -> {
                if (zbtClient != null) {
                    zbtClient.setEnabled(true);
                    zbtClient.requestLinkInfo();
                }
                int btState = android.provider.Settings.System.getInt(
                        getContentResolver(), "key_bt_state", 0);
                if (btState == 0) {
                    dev.hizpo.aa.zbt.BtConnector.connectLastPhoneIfIdle(AaService.this);
                }
            });
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            checkAndCleanStaleSession(false);
            emitState();
            return START_STICKY;
        }
        checkAndCleanStaleSession(false);
        applyConfigExtras(intent);
        String act = intent.getAction();
        if (ACTION_START.equals(act)) {
            if (zbtClient != null) exec.execute(() -> zbtClient.setEnabled(autoConnect));
            if (autoConnect && !suppressAutoReconnectForBtSession && activeSession == null && !connectingAttempt) {
                exec.execute(this::proactiveAutoConnect);
            }
            emitState();
        } else if (ACTION_CONNECT.equals(act)) {
            handleConnectRequest();
        } else if (ACTION_QUERY_STATE.equals(act)) {
            emitState();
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
            controlExec.execute(() -> {
                AaSession sess = activeSession;
                if (sess != null) sess.sendMediaKey(keyCode);
            });
        }

        @Override public void setNightMode(boolean night) {
            nightMode = night;
            controlExec.execute(() -> {
                AaSession sess = activeSession;
                if (sess != null) sess.setNightMode(night);
            });
        }

        @Override public void setBackcar(boolean active) {
            backcarActive = active;
            syncVideoFocus();
        }

        @Override public void updateConfig(boolean autoConn, int dens, int drvPos, int vr, int vf, boolean applyNow) {
            android.content.SharedPreferences.Editor ed = getSharedPreferences("aa_prefs", MODE_PRIVATE).edit();
            autoConnect = autoConn;
            ed.putBoolean("autoConnect", autoConn);
            if (zbtClient != null) exec.execute(() -> zbtClient.setEnabled(autoConn));
            if (dens >= 120 && dens <= 360) { density = dens; ed.putInt("density", dens); }
            if (drvPos == 0 || drvPos == 1) { driverPos = drvPos; ed.putInt("driverPos", drvPos); }
            if (vr >= 1 && vr <= 3) { videoRes = vr; ed.putInt("videoRes", vr); }
            if (vf == 1 || vf == 2) { videoFps = vf; ed.putInt("videoFps", vf); }
            ed.apply();
            if (applyNow && activeSession != null) {
                exec.execute(AaService.this::reconnectFastForConfig);
            }
        }

        @Override public void connect() {
            handleConnectRequest();
        }

        @Override public void disconnect(boolean restoreWifi) {
            manualConnectPending = false;
            suppressAutoReconnectForBtSession = true;
            teardownSessionAsync(restoreWifi, true);
        }
    };

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        try { unregisterReceiver(cmdRx); } catch (IllegalArgumentException ignored) { }
        aidlCallbacks.kill();
        teardownSessionBlocking(false, false);
        videoDecoder.release();
        if (zbtClient != null) zbtClient.stop();
        if (metadataServer != null) metadataServer.stop();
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
        teardownSessionBlocking(false, true);
        startWirelessSession();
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
            ServerSocket srv = openTcpServer();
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
            lastError = e instanceof java.net.SocketTimeoutException ? "tcp_timeout" : "session_failed";
            teardownSessionBlocking(true, false);
        }
    }

    private void proactiveAutoConnect() {
        if (!autoConnect || suppressAutoReconnectForBtSession || activeSession != null || connectingAttempt) return;
        if (btAaConnected && zbtClient != null && zbtClient.isConnected()) {
            startWirelessSession();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastAutoWakeMs < 5000L) return;
        lastAutoWakeMs = now;
        if (zbtClient != null) {
            zbtClient.setEnabled(true);
            zbtClient.requestLinkInfo();
        }
        int btState = android.provider.Settings.System.getInt(
                getContentResolver(), "key_bt_state", 0);
        if (btState == 0) {
            Log.i(TAG, "Auto-connect waking BT to reconnect last paired phone");
            dev.hizpo.aa.zbt.BtConnector.connectLastPhoneIfIdle(this);
        }
    }

    private void startWirelessSession() {
        long gen;
        synchronized (stateLock) {
            if (activeSession != null || connectingAttempt) {
                Log.i(TAG, "startWirelessSession skipped (activeSess=" + (activeSession != null)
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
            SoftApController.ApInfo ap = softAp.startBlocking(10_000L);
            if (attemptSeq.get() != gen) {
                Log.i(TAG, "startWirelessSession gen=" + gen + " cancelled during SoftAP");
                if (ap != null) softAp.stop(false);
                return;
            }
            if (ap == null) {
                synchronized (stateLock) {
                    if (attemptSeq.get() == gen) {
                        connectingAttempt = false;
                        currentState = "";
                        currentStage = "idle";
                        lastError = "softap_failed";
                    }
                }
                emitState();
                return;
            }

            ServerSocket srv = openTcpServer();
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
        } catch (Exception e) {
            if (attemptSeq.get() != gen) {
                Log.i(TAG, "startWirelessSession gen=" + gen + " aborted");
                return;
            }
            Log.w(TAG, "startWirelessSession failed: " + e.getMessage());
            lastError = e instanceof java.net.SocketTimeoutException ? "tcp_timeout" : "session_failed";
            teardownSessionBlocking(true, false);
        }
    }

    private static ServerSocket openTcpServer() throws IOException {
        ServerSocket srv = new ServerSocket();
        srv.setReuseAddress(true);
        srv.bind(new InetSocketAddress(TCP_PORT));
        srv.setSoTimeout(TCP_ACCEPT_TIMEOUT_MS);
        return srv;
    }

    private void acceptAndStartSession(long gen, ServerSocket srv) throws IOException {
        Socket phoneSock = srv.accept();
        closeQuietly(srv);
        synchronized (stateLock) {
            if (tcpServer == srv) tcpServer = null;
            if (attemptSeq.get() != gen) {
                closeQuietly(phoneSock);
                return;
            }
            currentStage = "tls";
        }
        Log.i(TAG, "Phone connected on TCP :" + TCP_PORT + " (gen=" + gen + ")");
        emitState();
        zbtClient.setPhoneLinkState(true);
        zbtClient.setA2dpEnabled(false);

        AaTransport transport = new AaTransport(phoneSock);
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
                }
                syncVideoFocus();
                emitState();
            }

            @Override public void onSessionEnded(String reason) {
                if (activeSession != holder[0]) return;
                Log.i(TAG, "Active session ended (" + reason + ") -> teardown");
                teardownSessionBlocking(true, true);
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
                videoDecoder.onFrame(nalData, offset, length, timestampUs);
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
                notifyAudioSpectrum(bands);
            }
        });
        holder[0] = session;

        synchronized (stateLock) {
            if (attemptSeq.get() != gen) {
                session.close();
                return;
            }
            activeSession = session;
            connectingAttempt = false;
        }
        syncVideoFocus();
        exec.execute(session::run);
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
            boolean wasActive = activeSession != null || tcpServer != null || connectingAttempt || !currentState.isEmpty();
            boolean wasUiVisible = uiVisible;
            AaSession oldSession = activeSession;
            ServerSocket oldServer = tcpServer;
            activeSession = null;
            tcpServer = null;
            activeAp = null;
            connectingAttempt = false;
            currentState = "";
            currentStage = "idle";
            uiVisible = false;
            if (clearError) lastError = "";
            return new DetachedSession(oldSession, oldServer, wasActive, wasUiVisible);
        }
    }

    private void finishCleanup(DetachedSession d, boolean restoreWifi) {
        if (wifiBootstrap != null) wifiBootstrap.reset();
        closeQuietly(d.server);
        if (d.session != null) {
            d.session.requestShutdown();
            d.session.close();
        }
        videoDecoder.resetSession();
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
        DetachedSession d = detachState(clearError);
        emitState();
        if (d.wasUiVisible) {
            notifyExitToHome();
            ProjectionActivity.exitToHome(this);
        }
        exec.execute(() -> finishCleanup(new DetachedSession(d.session, d.server, d.wasActive, false), restoreWifi));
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
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("206 Android Auto")
                .setContentText("Ready")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .build();
        startForeground(1, n);
    }
}
