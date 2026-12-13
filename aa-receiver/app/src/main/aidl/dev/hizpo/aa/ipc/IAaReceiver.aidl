package dev.hizpo.aa.ipc;

import android.view.MotionEvent;
import android.view.Surface;
import dev.hizpo.aa.ipc.IAaCallback;

interface IAaReceiver {
    void registerCallback(IAaCallback cb);
    void unregisterCallback(IAaCallback cb);
    void attachSurface(in Surface surface, int width, int height);
    void setVideoFocus(boolean projected);
    void dispatchTouch(in MotionEvent event, int viewWidth, int viewHeight);
    void sendKey(int keyCode);
    void setNightMode(boolean night);
    void setBackcar(boolean active);
    void updateConfig(boolean autoConnect, int density, int driverPos, int videoRes, int videoFps, boolean applyNow);
    void connect();
    void disconnect(boolean restoreWifi);
}
