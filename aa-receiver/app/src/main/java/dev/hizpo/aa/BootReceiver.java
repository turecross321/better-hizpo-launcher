package dev.hizpo.aa;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Starts {@link AaService} on cold boot and ACC key-on.
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action);
        boolean accOn = "com.nwd.action.ACTION_MCU_STATE_CHANGE".equals(action)
                && intent.getByteExtra("extra_mcu_state", (byte) -1) == 1;
        if (!boot && !accOn) return;
        try {
            context.startForegroundService(new Intent(context, AaService.class).setAction(AaService.ACTION_START));
        } catch (Throwable ignored) { }
    }
}
