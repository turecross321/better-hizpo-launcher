package dev.hizpo.aa.zbt;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Binds com.bt.bc03/.BTService ("com.bt.BTFeature") to power on Bluetooth and reconnect the last
 * paired phone when the head unit initiates an Android Auto connection from idle.
 */
public final class BtConnector {
    private static final String TAG = "206BtConn";
    private static final String DESCRIPTOR = "com.bt.BTFeature";
    private static final int TX_START_BT = 1;
    private static final int TX_IS_BT_ON = 3;
    private static final int TX_CONNECT_DEVICE = 4;

    private BtConnector() {}

    public static String getLocalBtName(Context context, String fallback) {
        try {
            String n = Settings.System.getString(context.getContentResolver(), "key_current_bt_name");
            if (n != null && !n.isEmpty()) return n;
        } catch (RuntimeException ignored) { }
        return fallback != null && !fallback.isEmpty() ? fallback : "BC8-Android";
    }

    public static int getBtState(Context context) {
        if (context == null) return 0;
        try {
            return Settings.System.getInt(context.getContentResolver(), "key_bt_state", 0);
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    public static String getConnectedPhoneName(Context context) {
        if (context == null) return "";
        try {
            if (getBtState(context) < 2) return "";
            String name = Settings.System.getString(context.getContentResolver(), "bt_phone_name");
            if (name != null && !name.isEmpty() && !name.contains(":")) return name;
        } catch (RuntimeException ignored) { }
        return "";
    }

    /**
     * Connects to the last paired phone only if HFP is currently idle (key_bt_state == 0).
     * Never calls connectDevice_BC when key_bt_state >= 1 because HFPManager disconnects first.
     */
    public static boolean connectLastPhoneIfIdle(Context context, BooleanSupplier stillRequested) {
        if (context == null || !stillRequested.getAsBoolean()) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "Refusing to run connectLastPhoneIfIdle on main thread");
            return false;
        }
        int btState = getBtState(context);
        if (btState >= 1) {
            Log.i(TAG, "BT already active (state=" + btState + "), skipping connectDevice_BC");
            return false;
        }

        final Context app = context.getApplicationContext();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<IBinder> ref = new AtomicReference<>();
        ServiceConnection sc = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                ref.set(service);
                latch.countDown();
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                latch.countDown();
            }
        };

        boolean bound = false;
        try {
            Intent intent = new Intent("com.bt.ACTION_START_SERVICE").setPackage("com.bt.bc03");
            bound = app.bindService(intent, sc, Context.BIND_AUTO_CREATE);
            if (!bound) {
                Log.w(TAG, "Failed to bind com.bt.bc03");
                return false;
            }
            latch.await(2500L, TimeUnit.MILLISECONDS);
            IBinder b = ref.get();
            if (b == null) {
                Log.w(TAG, "Timed out binding com.bt.bc03");
                return false;
            }
            if (!stillRequested.getAsBoolean()) return false;
            if (transactInt(b, TX_IS_BT_ON) == 0 && stillRequested.getAsBoolean()) {
                Log.i(TAG, "Powering on head unit Bluetooth");
                transactVoid(b, TX_START_BT);
                long deadline = elapsedMs() + 1500L;
                while (stillRequested.getAsBoolean() && elapsedMs() < deadline && transactInt(b, TX_IS_BT_ON) == 0) {
                    Thread.sleep(100L);
                }
                Thread.sleep(150L);
            }
            if (!stillRequested.getAsBoolean()) return false;
            if (getBtState(context) >= 1) {
                Log.i(TAG, "BT became active while binding, skipping connectDevice_BC");
                return false;
            }
            Log.i(TAG, "Requesting HFP/A2DP reconnect to last paired phone");
            transactConnectNull(b);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            Log.w(TAG, "connectLastPhoneIfIdle failed: " + e.getMessage());
            return false;
        } finally {
            if (bound) {
                try { app.unbindService(sc); } catch (IllegalArgumentException ignored) { }
            }
        }
    }

    private static long elapsedMs() {
        long t = SystemClock.elapsedRealtime();
        return t > 0L ? t : (System.nanoTime() / 1_000_000L);
    }

    private static int transactInt(IBinder b, int code) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            b.transact(code, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactVoid(IBinder b, int code) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            b.transact(code, data, reply, 0);
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactConnectNull(IBinder b) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(0); // null BTDevice -> last paired phone
            b.transact(TX_CONNECT_DEVICE, data, reply, 0);
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
