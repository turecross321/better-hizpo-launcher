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
import android.util.Log;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    private static volatile AaService instance;

    private final ExecutorService exec = Executors.newCachedThreadPool();
    private final ExecutorService touchExec = Executors.newSingleThreadExecutor();
    private final VideoDecoder videoDecoder = new VideoDecoder();
    private MetadataServer metadataServer;
    private ZbtClient zbtClient;
    private SoftApController softAp;
    private AaWifiBootstrap wifiBootstrap;
    private volatile ServerSocket tcpServer;
    private volatile AaSession activeSession;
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
    private volatile boolean btAaConnected;
    private volatile boolean manualConnectPending;
    private volatile boolean suppressAutoReconnectForBtSession;
    private volatile boolean nightMode;
    private volatile int density = 220;
    private volatile int driverPos = 0;
    private volatile int videoRes = 2;
    private volatile int videoFps = 1;

    public static void attachSurface(android.view.Surface surface) {
        AaService s = instance;
        if (s == null) return;
        s.surfaceReady = surface != null;
        s.videoDecoder.setSurface(surface);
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
        AaSession sess = activeSession;
        if (sess == null) return;
        final boolean focus = uiVisible && surfaceReady;
        exec.execute(() -> sess.setVideoFocus(focus));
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
                    emitState();
                    break;
                case ACTION_HIDE:
                    uiVisible = false;
                    if (activeSession != null) {
                        final AaSession sess = activeSession;
                        exec.execute(() -> sess.setVideoFocus(false));
                    }
                    emitState();
                    ProjectionActivity.exitToHome(AaService.this);
                    break;
                case ACTION_DISCONNECT: {
                    manualConnectPending = false;
                    suppressAutoReconnectForBtSession = true;
                    boolean restoreWifi = intent.getBooleanExtra("restoreWifi", true);
                    exec.execute(() -> teardownSession(restoreWifi));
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
                    if (activeSession != null) {
                        final boolean night = nightMode;
                        final AaSession sess = activeSession;
                        exec.execute(() -> sess.setNightMode(night));
                    }
                    break;
                case ACTION_BACKCAR:
                    if (activeSession != null) {
                        final boolean active = !intent.getBooleanExtra("active", false) && uiVisible;
                        final AaSession sess = activeSession;
                        exec.execute(() -> sess.setVideoFocus(active));
                    }
                    break;
                case ACTION_MEDIA_KEY:
                    if (activeSession != null) {
                        final int keyCode = intent.getIntExtra("keyCode", 85);
                        final AaSession sess = activeSession;
                        exec.execute(() -> sess.sendMediaKey(keyCode));
                    }
                    break;
                case "com.nwd.action.ACTION_MCU_STATE_CHANGE": {
                    byte mcu = intent.getByteExtra("extra_mcu_state", (byte) -1);
                    if (mcu == 3 || mcu == 0) exec.execute(() -> teardownSession(false));
                    break;
                }
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        android.content.SharedPreferences prefs = getSharedPreferences("aa_prefs", MODE_PRIVATE);
        autoConnect = prefs.getBoolean("autoConnect", true);
        density = prefs.getInt("density", 220);
        driverPos = prefs.getInt("driverPos", 0);
        videoRes = prefs.getInt("videoRes", 2);
        videoFps = prefs.getInt("videoFps", 1);
        nightMode = android.provider.Settings.System.getInt(
                getContentResolver(), "high_beam_state", 0) != 0;
        startForegroundNotification();
        videoDecoder.setOnKeyframeNeeded(() -> {
            AaSession sess = activeSession;
            if (sess != null && uiVisible && surfaceReady) {
                exec.execute(() -> {
                    sess.setVideoFocus(false);
                    sess.setVideoFocus(true);
                });
            }
        });
        metadataServer = new MetadataServer();
        metadataServer.start();
        softAp = new SoftApController(this);
        zbtClient = new ZbtClient(new ZbtClient.Listener() {
            @Override public void onBtLinkChanged(boolean aaConnected, String localMac, String localName, String phoneMac, String phoneName) {
                btAaConnected = aaConnected;
                if (localMac != null && !localMac.isEmpty()) localBtMac = localMac;
                if (localName != null && !localName.isEmpty()) localBtName = localName;
                if (phoneName != null && !phoneName.isEmpty()) currentPhone = phoneName;
                if (!aaConnected) suppressAutoReconnectForBtSession = false;
                Log.i(TAG, "onBtLinkChanged aa=" + aaConnected + " auto=" + autoConnect
                        + " manual=" + manualConnectPending + " suppress=" + suppressAutoReconnectForBtSession
                        + " activeSess=" + (activeSession != null));
                if (aaConnected && ((autoConnect && !suppressAutoReconnectForBtSession) || manualConnectPending)
                        && activeSession == null) {
                    manualConnectPending = false;
                    lastError = "";
                    currentState = "connecting";
                    currentStage = "softap";
                    emitState();
                    exec.execute(AaService.this::startWirelessSession);
                } else if (!aaConnected && currentState.equals("connecting")) {
                    currentState = "";
                    currentStage = "idle";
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
        f.addAction("com.nwd.action.ACTION_MCU_STATE_CHANGE");
        registerReceiver(cmdRx, f);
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
            if (!en && currentState.isEmpty()) exec.execute(() -> teardownSession(false));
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
        Log.i(TAG, "handleConnectRequest activeSess=" + (activeSession != null) + " btAa=" + btAaConnected);
        if (activeSession != null) {
            emitState();
            return;
        }
        manualConnectPending = true;
        suppressAutoReconnectForBtSession = false;
        lastError = "";
        int btState = android.provider.Settings.System.getInt(
                getContentResolver(), "key_bt_state", 0);
        if (btAaConnected) {
            manualConnectPending = false;
            currentState = "connecting";
            currentStage = "softap";
            emitState();
            exec.execute(this::startWirelessSession);
        } else if (btState == 0) {
            currentStage = "bt_waking";
            dev.hizpo.aa.zbt.BtConnector.connectLastPhoneIfIdle(this);
            emitState();
        } else {
            currentStage = "bt_waking";
            if (zbtClient != null) {
                exec.execute(() -> {
                    zbtClient.setEnabled(true);
                    zbtClient.requestLinkInfo();
                });
            }
            emitState();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            applyConfigExtras(intent);
            String act = intent.getAction();
            if (ACTION_START.equals(act)) {
                if (zbtClient != null) exec.execute(() -> zbtClient.setEnabled(autoConnect));
                emitState();
            } else if (ACTION_CONNECT.equals(act)) {
                handleConnectRequest();
            } else if (ACTION_QUERY_STATE.equals(act)) {
                emitState();
            }
        }
        return START_STICKY;
    }

    private final android.os.RemoteCallbackList<IAaCallback> aidlCallbacks =
            new android.os.RemoteCallbackList<>();
    private final IAaReceiver.Stub aidlBinder = new IAaReceiver.Stub() {
        @Override public void registerCallback(IAaCallback cb) {
            if (cb != null) {
                aidlCallbacks.register(cb);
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
            AaService.attachSurface(surface);
        }

        @Override public void setVideoFocus(boolean projected) {
            AaService.setUiActive(projected);
        }

        @Override public void dispatchTouch(android.view.MotionEvent event, int viewWidth, int viewHeight) {
            if (event != null) AaService.dispatchTouch(event, viewWidth, viewHeight);
        }

        @Override public void sendKey(int keyCode) {
            AaSession sess = activeSession;
            if (sess != null) exec.execute(() -> sess.sendMediaKey(keyCode));
        }

        @Override public void setNightMode(boolean night) {
            nightMode = night;
            AaSession sess = activeSession;
            if (sess != null) exec.execute(() -> sess.setNightMode(night));
        }

        @Override public void setBackcar(boolean active) {
            AaSession sess = activeSession;
            if (sess != null) {
                final boolean focus = !active && uiVisible && surfaceReady;
                exec.execute(() -> sess.setVideoFocus(focus));
            }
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
            exec.execute(() -> teardownSession(restoreWifi));
        }
    };

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        try { unregisterReceiver(cmdRx); } catch (IllegalArgumentException ignored) { }
        aidlCallbacks.kill();
        teardownSession(false);
        videoDecoder.release();
        if (zbtClient != null) zbtClient.stop();
        if (metadataServer != null) metadataServer.stop();
        touchExec.shutdownNow();
        exec.shutdownNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return aidlBinder;
    }

    private synchronized void reconnectFastForConfig() {
        SoftApController.ApInfo ap = activeAp;
        if (ap == null || activeSession == null) {
            teardownSession(false);
            startWirelessSession();
            return;
        }
        Log.i(TAG, "reconnectFastForConfig density=" + density + " driverPos=" + driverPos
                + " res=" + videoRes + " fps=" + videoFps);
        currentState = "connecting";
        currentStage = "tcp_wait";
        lastError = "";
        emitState();
        if (wifiBootstrap != null) wifiBootstrap.reset();
        if (activeSession != null) {
            activeSession.requestShutdown();
            activeSession.close();
            activeSession = null;
        }
        try {
            if (tcpServer != null) {
                try { tcpServer.close(); } catch (IOException ignored) { }
            }
            tcpServer = new ServerSocket(TCP_PORT);
            tcpServer.setSoTimeout(20_000);
            wifiBootstrap.start(ap);
            startAcceptAndSession();
        } catch (Exception e) {
            Log.w(TAG, "reconnectFastForConfig failed: " + e.getMessage());
            lastError = e instanceof java.net.SocketTimeoutException ? "tcp_timeout" : "session_failed";
            teardownSession(true);
        }
    }

    private synchronized void startWirelessSession() {
        Log.i(TAG, "startWirelessSession activeSess=" + (activeSession != null));
        if (activeSession != null) return;
        try {
            currentStage = "softap";
            lastError = "";
            emitState();
            SoftApController.ApInfo ap = softAp.startBlocking(10_000L);
            if (ap == null) {
                currentState = "";
                currentStage = "idle";
                lastError = "softap_failed";
                emitState();
                return;
            }
            activeAp = ap;
            currentStage = "tcp_wait";
            emitState();
            if (tcpServer != null) {
                try { tcpServer.close(); } catch (IOException ignored) { }
            }
            tcpServer = new ServerSocket(TCP_PORT);
            tcpServer.setSoTimeout(20_000);
            wifiBootstrap.start(ap);
            startAcceptAndSession();
        } catch (Exception e) {
            Log.w(TAG, "startWirelessSession failed: " + e.getMessage());
            lastError = e instanceof java.net.SocketTimeoutException ? "tcp_timeout" : "session_failed";
            teardownSession(true);
        }
    }

    private void startAcceptAndSession() throws IOException {
        Socket phoneSock = tcpServer.accept();
        Log.i(TAG, "Phone connected on TCP :" + TCP_PORT);
        try { tcpServer.close(); } catch (IOException ignored) { }
        tcpServer = null;

        currentStage = "tls";
        emitState();
        zbtClient.setPhoneLinkState(true);
        zbtClient.setA2dpEnabled(false);

        AaTransport transport = new AaTransport(phoneSock);
        final int w = dev.hizpo.aa.protocol.ServiceDiscovery.videoWidth(videoRes);
        final int h = dev.hizpo.aa.protocol.ServiceDiscovery.videoHeight(videoRes);
        AaSession session = new AaSession(this, transport, metadataServer, localBtMac,
                nightMode, density, driverPos, videoRes, videoFps, new AaSession.Callbacks() {
            @Override public void onSessionReady() {
                currentState = "auto_wireless";
                currentStage = "ready";
                lastError = "";
                syncVideoFocus();
                emitState();
            }

            @Override public void onSessionEnded(String reason) {
                teardownSession(true);
            }

            @Override public void onExitToHome() {
                uiVisible = false;
                emitState();
                notifyExitToHome();
                ProjectionActivity.exitToHome(AaService.this);
            }

            @Override public void onVideoConfig(byte[] configData) {
                videoDecoder.onConfig(configData, w, h);
            }

            @Override public void onVideoFrame(byte[] nalData, int offset, int length, long timestampUs) {
                videoDecoder.onFrame(nalData, offset, length, timestampUs);
            }

            @Override public void onMicState(boolean active, float level) {
                notifyMicState(active, level);
            }

            @Override public void onAudioSpectrum(float[] bands) {
                notifyAudioSpectrum(bands);
            }
        });
        activeSession = session;
        exec.execute(session::run);
    }

    private synchronized void teardownSession(boolean restoreWifi) {
        boolean wasActive = activeSession != null || tcpServer != null || !currentState.isEmpty();
        boolean wasUiVisible = uiVisible;
        activeAp = null;
        if (wifiBootstrap != null) wifiBootstrap.reset();
        if (tcpServer != null) {
            try { tcpServer.close(); } catch (IOException ignored) { }
            tcpServer = null;
        }
        if (activeSession != null) {
            activeSession.requestShutdown();
            activeSession.close();
            activeSession = null;
        }
        if (zbtClient != null && wasActive) {
            zbtClient.setPhoneLinkState(false);
            zbtClient.setA2dpEnabled(true);
        }
        if (softAp != null && wasActive) softAp.stop(restoreWifi);
        currentState = "";
        currentStage = "idle";
        uiVisible = false;
        emitState();
        if (wasUiVisible) {
            notifyExitToHome();
            ProjectionActivity.exitToHome(this);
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
        synchronized (aidlCallbacks) {
            int n = aidlCallbacks.beginBroadcast();
            for (int idx = 0; idx < n; idx++) {
                try {
                    aidlCallbacks.getBroadcastItem(idx).onStateChanged(
                            currentState, currentStage, lastError, safeBt, currentPhone, uiVisible);
                } catch (android.os.RemoteException ignored) { }
            }
            aidlCallbacks.finishBroadcast();
        }
        Intent i = new Intent(ACTION_STATE)
                .setPackage("dev.hizpo.launcher")
                .putExtra("state", currentState)
                .putExtra("stage", currentStage)
                .putExtra("error", lastError)
                .putExtra("localBtName", safeBt)
                .putExtra("uiVisible", uiVisible ? 1 : 0)
                .putExtra("phoneName", currentPhone);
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
