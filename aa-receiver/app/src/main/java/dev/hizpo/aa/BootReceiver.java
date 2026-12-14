package dev.hizpo.aa;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/**
 * Starts {@link AaService} and suppresses stock Z-Link on Direct Boot, cold boot, and ACC wake.
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        boolean lockedBoot = Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action);
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action);
        boolean accOn = "com.nwd.action.ACTION_MCU_STATE_CHANGE".equals(action)
                && readNumericExtra(intent, "extra_mcu_state", -1) == 1;
        int sleepWake = "com.nwd.ACTION_AUTO_SLEEP_WAKE_STATE".equals(action)
                ? readNumericExtra(intent, "extra_sleep_wake_state", -1)
                : -1;
        boolean wake = sleepWake == 1 || sleepWake == 2;
        if (!lockedBoot && !boot && !accOn && !wake) return;

        // Let the service own suppression so it gets the completion callback and
        // can re-arm the bridge. A competing call here consumes the rate limit.
        if ((accOn || wake) && AaService.isRunning()) {
            return;
        }
        try {
            Intent svc = new Intent(context, AaService.class)
                    .setAction(AaService.ACTION_START)
                    .putExtra("wakeReason", action);
            context.startForegroundService(svc);
        } catch (RuntimeException e) {
            Log.w("206AaBoot", "Unable to start AA receiver", e);
            ZlinkKiller.enforceAsync(context, true);
        }
    }

    static int readNumericExtra(Intent intent, String key, int fallback) {
        Bundle extras = intent != null ? intent.getExtras() : null;
        if (extras == null) return fallback;
        Object v = extras.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        return fallback;
    }
}
