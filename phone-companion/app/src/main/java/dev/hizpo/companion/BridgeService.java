package dev.hizpo.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground service keeping the Pi 5 ADB reverse tunnel and local Head Unit HTTP proxy alive
 * while driving.
 */
public final class BridgeService extends Service {
    private static final String CHANNEL_ID = "car_bridge_channel";
    private static final int NOTIF_ID = 2061;

    public final class LocalBinder extends Binder {
        public BridgeService getService() { return BridgeService.this; }
    }

    public interface StateListener {
        void onStateChanged(boolean tunnelConnected, String tunnelDetail, String headUnitIp);
    }

    private final IBinder binder = new LocalBinder();
    private Prefs prefs;
    private WifiTracker wifiTracker;
    private AdbTunnelClient adbTunnel;
    private HeadUnitProxyServer proxyServer;
    private RollbackVault rollbackVault;
    private volatile StateListener stateListener;
    private volatile boolean tunnelConnected;
    private volatile String tunnelDetail = "Standby (car only)";
    private volatile String currentHuIp;
    private volatile boolean manualForceConnect;

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        wifiTracker = new WifiTracker(this);
        rollbackVault = new RollbackVault(this);
        adbTunnel = new AdbTunnelClient(prefs, wifiTracker, (connected, detail) -> {
            tunnelConnected = connected;
            tunnelDetail = detail;
            updateNotification();
            notifyListener();
        });
        proxyServer = new HeadUnitProxyServer(this, prefs, adbTunnel, wifiTracker);
        wifiTracker.addListener((net, verifiedHuIp) -> {
            currentHuIp = verifiedHuIp;
            syncConnectionState();
            updateNotification();
            notifyListener();
        });

        createChannel();
        startForeground(NOTIF_ID, buildNotification());
        wifiTracker.start();
        // Do NOT connect 24/7 — wait until the car's AA Wi-Fi (port 5555) is actually present
        syncConnectionState();
    }

    private synchronized void syncConnectionState() {
        boolean shouldRun = currentHuIp != null || manualForceConnect;
        if (shouldRun) {
            proxyServer.start();
            adbTunnel.start();
            adbTunnel.sendHello();
        } else {
            proxyServer.stop();
            adbTunnel.stop();
            tunnelConnected = false;
            tunnelDetail = "Standby (car only)";
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        proxyServer.stop();
        adbTunnel.stop();
        wifiTracker.stop();
        super.onDestroy();
    }

    public void reconnect() {
        wifiTracker.reprobe();
        if (currentHuIp != null || manualForceConnect) {
            adbTunnel.stop();
            adbTunnel.start();
        }
    }

    public void setManualForceConnect(boolean force) {
        manualForceConnect = force;
        syncConnectionState();
        updateNotification();
        notifyListener();
    }

    public boolean isManualForceConnect() {
        return manualForceConnect;
    }

    public void setStateListener(StateListener l) {
        this.stateListener = l;
        notifyListener();
    }

    public WifiTracker getWifiTracker() { return wifiTracker; }
    public RollbackVault getRollbackVault() { return rollbackVault; }
    public boolean isTunnelConnected() { return tunnelConnected; }
    public String getTunnelDetail() { return tunnelDetail; }
    public String getHeadUnitIp() { return wifiTracker.resolveHeadUnitIp(prefs); }

    private void notifyListener() {
        StateListener l = stateListener;
        if (l != null) {
            l.onStateChanged(tunnelConnected, tunnelDetail, wifiTracker.resolveHeadUnitIp(prefs));
        }
    }

    private void createChannel() {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Hizpo Bridge", NotificationManager.IMPORTANCE_LOW);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String hu = currentHuIp != null ? ("Car ADB " + currentHuIp) : "Car Offline";
        String piLabel = tunnelConnected ? "Pi 5 Live" : tunnelDetail;
        String text = piLabel + " · " + hu;
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_car)
                .setContentTitle("Hizpo Bridge")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification());
    }
}
