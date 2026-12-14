package dev.hizpo.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * Ensures {@link HomeActivity} launches on cold boot or ACC key-on even if the activity was
 * previously removed by the vendor sleep/task cleaner.
 */
public final class WakeReceiver extends BroadcastReceiver {
    static final String ACTION_MCU_STATE_CHANGE = "com.nwd.action.ACTION_MCU_STATE_CHANGE";
    static final String ACTION_MCU_POWER_OFF = "com.nwd.action.ACTION_MCU_POWER_OFF";
    static final String EXTRA_MCU_STATE = "extra_mcu_state";
    static final String EXTRA_WAKE_LAUNCH = "wake_launch";

    private static final long LAUNCH_DEBOUNCE_MS = 1500L;
    private static long lastLaunchElapsedMs = -10_000L;

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action);
        boolean accOn = ACTION_MCU_STATE_CHANGE.equals(action)
                && intent.getByteExtra(EXTRA_MCU_STATE, (byte) -1) == 1;
        if (!boot && !accOn) return;
        if (accOn && HomeActivity.isAlive()) return; // HomeActivity's own receiver handles warm wake
        long now = SystemClock.elapsedRealtime();
        if (now - lastLaunchElapsedMs < LAUNCH_DEBOUNCE_MS) return;
        lastLaunchElapsedMs = now;
        Intent launch = new Intent(context, HomeActivity.class)
                .putExtra(EXTRA_WAKE_LAUNCH, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            context.startActivity(launch);
        } catch (Throwable ignored) { }
    }
}
