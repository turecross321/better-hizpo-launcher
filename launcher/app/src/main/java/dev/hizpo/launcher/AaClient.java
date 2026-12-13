package dev.hizpo.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.RemoteException;
import android.view.MotionEvent;
import android.view.Surface;

import dev.hizpo.aa.ipc.IAaCallback;
import dev.hizpo.aa.ipc.IAaReceiver;

/**
 * Bound AIDL client to {@code dev.hizpo.aa/.AaService}, replacing blind broadcasts for
 * embedded surface projection, touch forwarding, live mic/spectrum callbacks, and control.
 */
final class AaClient {
    interface Listener {
        default void onBound(boolean bound) {}
        default void onStateChanged(String state, String stage, String error,
                                    String localBtName, String phoneName, boolean uiVisible) {}
        default void onMicStateChanged(boolean active, float level) {}
        default void onAudioSpectrum(float[] bands) {}
        default void onExitToHome() {}
    }

    private final Context app;
    private final Listener listener;
    private volatile IAaReceiver service;
    private boolean bindRequested;

    private final IAaCallback.Stub callback = new IAaCallback.Stub() {
        @Override public void onStateChanged(String state, String stage, String error,
                                             String localBtName, String phoneName, boolean uiVisible) {
            listener.onStateChanged(state, stage, error, localBtName, phoneName, uiVisible);
        }

        @Override public void onMicStateChanged(boolean active, float level) {
            listener.onMicStateChanged(active, level);
        }

        @Override public void onAudioSpectrum(float[] bands) {
            listener.onAudioSpectrum(bands);
        }

        @Override public void onExitToHome() {
            listener.onExitToHome();
        }
    };

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            IAaReceiver rx = IAaReceiver.Stub.asInterface(binder);
            service = rx;
            if (rx != null) {
                try {
                    rx.registerCallback(callback);
                } catch (RemoteException ignored) { }
            }
            listener.onBound(rx != null);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
            listener.onBound(false);
        }
    };

    AaClient(Context context, Listener listener) {
        this.app = context.getApplicationContext();
        this.listener = listener != null ? listener : new Listener() {};
    }

    void bind() {
        if (bindRequested) return;
        bindRequested = true;
        try {
            Intent i = new Intent().setComponent(new ComponentName(AndroidAuto.PACKAGE, "dev.hizpo.aa.AaService"));
            if (!app.bindService(i, conn, Context.BIND_AUTO_CREATE)) {
                bindRequested = false;
            }
        } catch (SecurityException | IllegalArgumentException e) {
            bindRequested = false;
        }
    }

    void unbind() {
        if (!bindRequested) return;
        bindRequested = false;
        IAaReceiver rx = service;
        service = null;
        if (rx != null) {
            try { rx.unregisterCallback(callback); } catch (RemoteException ignored) { }
        }
        try { app.unbindService(conn); } catch (IllegalArgumentException ignored) { }
    }

    boolean isBound() {
        return service != null;
    }

    void attachSurface(Surface surface, int width, int height) {
        IAaReceiver rx = service;
        if (rx == null) return;
        try { rx.attachSurface(surface, width, height); } catch (RemoteException ignored) { }
    }

    void setVideoFocus(boolean projected) {
        IAaReceiver rx = service;
        if (rx == null) return;
        try { rx.setVideoFocus(projected); } catch (RemoteException ignored) { }
    }

    void dispatchTouch(MotionEvent ev, int viewWidth, int viewHeight) {
        IAaReceiver rx = service;
        if (rx == null || ev == null) return;
        try { rx.dispatchTouch(ev, viewWidth, viewHeight); } catch (RemoteException ignored) { }
    }

    void sendKey(int keyCode) {
        IAaReceiver rx = service;
        if (rx == null) {
            AndroidAuto.sendMediaKey(app, keyCode);
            return;
        }
        try { rx.sendKey(keyCode); } catch (RemoteException e) { AndroidAuto.sendMediaKey(app, keyCode); }
    }

    void setNightMode(boolean night) {
        IAaReceiver rx = service;
        if (rx == null) {
            AndroidAuto.setNightMode(app, night);
            return;
        }
        try { rx.setNightMode(night); } catch (RemoteException e) { AndroidAuto.setNightMode(app, night); }
    }

    void setBackcar(boolean active) {
        IAaReceiver rx = service;
        if (rx == null) {
            AndroidAuto.sendBackcar(app, active);
            return;
        }
        try { rx.setBackcar(active); } catch (RemoteException e) { AndroidAuto.sendBackcar(app, active); }
    }

    void updateConfig(boolean autoConnect, int density, int driverPos, int videoRes, int videoFps, boolean applyNow) {
        IAaReceiver rx = service;
        if (rx == null) {
            AndroidAuto.setAutoConnect(app, autoConnect);
            AndroidAuto.sendConfig(app, density, driverPos != 0, videoRes, videoFps, applyNow);
            return;
        }
        try {
            rx.updateConfig(autoConnect, density, driverPos, videoRes, videoFps, applyNow);
        } catch (RemoteException e) {
            AndroidAuto.setAutoConnect(app, autoConnect);
            AndroidAuto.sendConfig(app, density, driverPos != 0, videoRes, videoFps, applyNow);
        }
    }

    void disconnect(boolean restoreWifi) {
        IAaReceiver rx = service;
        if (rx == null) {
            AndroidAuto.disconnect(app, restoreWifi);
            return;
        }
        try { rx.disconnect(restoreWifi); } catch (RemoteException e) { AndroidAuto.disconnect(app, restoreWifi); }
    }
}
