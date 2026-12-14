package dev.hizpo.aa;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.UserManager;

import java.util.Map;

/**
 * Direct-Boot-safe preferences helper so {@link AaService} and {@link dev.hizpo.aa.zbt.SoftApController}
 * can read/write {@code aa_prefs} both before and after first user unlock.
 */
public final class AaPrefs {
    private static final String PREFS_NAME = "aa_prefs";
    private static final String MIGRATED = "legacy_prefs_migrated";
    private static volatile boolean migrationDone;

    private AaPrefs() {}

    public static SharedPreferences get(Context context) {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        Context dp = app.createDeviceProtectedStorageContext();
        if (dp == null) return null;
        SharedPreferences prefs = dp.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!migrationDone && !app.isDeviceProtectedStorage()) {
            synchronized (AaPrefs.class) {
                if (!migrationDone) {
                    try {
                        UserManager um = app.getSystemService(UserManager.class);
                        if (prefs.getBoolean(MIGRATED, false)) {
                            migrationDone = true;
                        } else if (um != null && um.isUserUnlocked()) {
                            // Moving the whole file would overwrite configuration and AP
                            // credentials already written during LOCKED_BOOT_COMPLETED.
                            SharedPreferences.Editor edit = prefs.edit();
                            Map<String, ?> legacy = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getAll();
                            for (Map.Entry<String, ?> entry : legacy.entrySet()) {
                                String key = entry.getKey();
                                if (prefs.contains(key)) continue;
                                Object value = entry.getValue();
                                if (value instanceof Boolean) edit.putBoolean(key, (Boolean) value);
                                else if (value instanceof Integer) edit.putInt(key, (Integer) value);
                                else if (value instanceof String) edit.putString(key, (String) value);
                            }
                            edit.putBoolean(MIGRATED, true).apply();
                            migrationDone = true;
                        }
                    } catch (IllegalStateException | SecurityException ignored) { }
                }
            }
        }
        return prefs;
    }
}
