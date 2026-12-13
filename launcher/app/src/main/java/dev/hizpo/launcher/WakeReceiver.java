package dev.hizpo.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Ensures {@link HomeActivity} launches on cold boot or ACC key-on even if the activity was
 * previously removed by the vendor sleep/task cleaner.
 */
public final class WakeReceiver extends BroadcastReceiver {
    static final String ACTION_MCU_STATE_CHANGE = "com.nwd.action.ACTION_MCU_STATE_CHANGE";
    static final String ACTION_MCU_POWER_OFF = "com.nwd.action.ACTION_MCU_POWER_OFF";
    static final String EXTRA_MCU_STATE = "extra_mcu_state";

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action);
        boolean accOn = ACTION_MCU_STATE_CHANGE.equals(action)
                && intent.getByteExtra(EXTRA_MCU_STATE, (byte) -1) == 1;
        if (!boot && !accOn) return;
        if (accOn && HomeActivity.isAlive()) return; // HomeActivity's own receiver handles warm wake
        Intent launch = new Intent(context, HomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            context.startActivity(launch);
        } catch (Throwable ignored) { }
    }
}
