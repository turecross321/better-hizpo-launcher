package dev.hizpo.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.Settings;
import android.util.Log;

import java.util.Date;
import java.util.List;

/**
 * The crash shield: if the launcher keeps dying, the driver is handed RecoveryActivity (stock launcher, Android
 * settings, retry, restart) instead of a black screen or a crash loop on a unit with no keyboard.
 *
 * Two independent detectors, because some deaths never reach the Java uncaught handler (native / GL driver faults,
 * the watchdog, an ANR kill):
 * <ul>
 * <li>crashes the handler saw: {@link #WINDOW_MS} window, {@link #CRASH_LIMIT} crashes;</li>
 * <li>"unhealthy boots": HomeActivity started and never reached {@link #markHealthy} ({@link #BOOT_LIMIT} in a row).</li>
 * </ul>
 * State lives in its own SharedPreferences file ("launcher_safety"), always written with commit() so it survives the
 * process dying a microsecond later. Every public entry point swallows Throwable: the shield must never be what crashes.
 * The pure decision functions at the top are unit-tested; they touch no Android API.
 */
final class SafeFallback {
    static final String TAG = "206Safety";
    static final String PREFS = "launcher_safety";
    static final String STOCK_LAUNCHER = "com.android.launcher";
    static final String HOME_ACTIVITY = "dev.hizpo.launcher.HomeActivity";
    static final String RECOVERY_ACTIVITY = "dev.hizpo.launcher.RecoveryActivity";
    /** String extra on the RecoveryActivity intent: the crash summary to show. */
    static final String EXTRA_SUMMARY = "summary";

    static final long WINDOW_MS = 60_000L;
    static final int CRASH_LIMIT = 2;
    static final int BOOT_LIMIT = 3;
    /** A boot counted as unhealthy this long ago no longer adds up with a new one (the unit was just killed for memory etc.). */
    static final long BOOT_STALE_MS = 10 * 60_000L;
    static final int MAX_TIMES = 8;
    private static final int MAX_FRAMES = 6, CAUSE_FRAMES = 3, MAX_SUMMARY = 2400;

    private static final String K_TIMES = "crashTimes", K_SUMMARY = "lastCrash", K_BOOTS = "unhealthyBoots",
            K_LAST_BOOT = "lastBootMs", K_RESET = "resetPending";

    private static boolean installed, inHandler;

    private SafeFallback() { }

    // ---- Pure logic (unit-tested) ----------------------------------------------------------------------------

    /** True if at least {@link #CRASH_LIMIT} of the first {@code count} crash times lie within {@link #WINDOW_MS} of nowMs. */
    static boolean shouldEnterRecovery(long[] crashTimesMs, int count, long nowMs) {
        return shouldEnterRecovery(crashTimesMs, count, nowMs, 0);
    }

    /** As above, or the launcher died {@link #BOOT_LIMIT} or more times in a row before it was healthy. */
    static boolean shouldEnterRecovery(long[] crashTimesMs, int count, long nowMs, int unhealthyBoots) {
        if (unhealthyBoots >= BOOT_LIMIT) return true;
        if (crashTimesMs == null) return false;
        int n = Math.min(Math.max(count, 0), crashTimesMs.length);
        int recent = 0;
        for (int i = 0; i < n; i++) {
            long age = nowMs - crashTimesMs[i];
            if (Math.abs(age) <= WINDOW_MS) recent++; // abs: a clock set back (GPS time sync) must not hide a loop
        }
        return recent >= CRASH_LIMIT;
    }

    /** The unhealthy-boot count to trust: dropped to 0 if the last unhealthy boot began too long ago. */
    static int liveUnhealthyBoots(int boots, long lastBootMs, long nowMs) {
        if (boots <= 0) return 0;
        if (Math.abs(nowMs - lastBootMs) > BOOT_STALE_MS) return 0;
        return boots;
    }

    /** "Class: message" plus the top frames and, if different, the root cause. Never throws, never returns null. */
    static String formatCrash(Throwable t) {
        if (t == null) return "Unknown failure (no exception)";
        StringBuilder sb = new StringBuilder();
        try {
            appendThrowable(sb, t, MAX_FRAMES);
            Throwable root = t;
            for (int i = 0; i < 16 && root.getCause() != null && root.getCause() != root; i++) root = root.getCause();
            if (root != t) {
                sb.append("Caused by: ");
                appendThrowable(sb, root, CAUSE_FRAMES);
            }
        } catch (Throwable ignored) {
            if (sb.length() == 0) sb.append(t.getClass().getName());
        }
        return sb.length() > MAX_SUMMARY ? sb.substring(0, MAX_SUMMARY) + "\n…" : sb.toString();
    }

    private static void appendThrowable(StringBuilder sb, Throwable t, int frames) {
        sb.append(t.getClass().getName());
        String msg = t.getMessage();
        if (msg != null && !msg.isEmpty()) sb.append(": ").append(msg);
        sb.append('\n');
        StackTraceElement[] st = t.getStackTrace();
        int n = st == null ? 0 : Math.min(frames, st.length);
        for (int i = 0; i < n; i++) sb.append("  at ").append(st[i]).append('\n');
        if (st != null && st.length > n) sb.append("  … ").append(st.length - n).append(" more\n");
    }

    static long[] parseTimes(String s) {
        if (s == null || s.isEmpty()) return new long[0];
        String[] parts = s.split(",");
        long[] out = new long[parts.length];
        int n = 0;
        for (String p : parts) {
            try {
                long v = Long.parseLong(p.trim()); // parsed before n moves: a bad entry must not leave a hole
                out[n++] = v;
            } catch (NumberFormatException ignored) { }
        }
        return n == out.length ? out : java.util.Arrays.copyOf(out, n);
    }

    static String joinTimes(long[] times) {
        StringBuilder sb = new StringBuilder();
        for (long t : times) {
            if (sb.length() > 0) sb.append(',');
            sb.append(t);
        }
        return sb.toString();
    }

    /** The times with one more at the end, keeping only the newest {@link #MAX_TIMES}. */
    static long[] appendTime(long[] times, long t) {
        int keep = Math.min(times.length, MAX_TIMES - 1);
        long[] out = new long[keep + 1];
        System.arraycopy(times, times.length - keep, out, 0, keep);
        out[keep] = t;
        return out;
    }

    // ---- Android side ----------------------------------------------------------------------------------------

    /** MODE_MULTI_PROCESS: RecoveryActivity runs in its own process and writes this file too (re-read on every call). */
    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    /**
     * First thing in HomeActivity.onCreate, before any engine or view exists: chains an uncaught-exception handler that
     * records the crash synchronously and, if that makes a loop, opens RecoveryActivity before the process dies.
     */
    static void install(Context c) {
        try {
            final Context app = c.getApplicationContext();
            synchronized (SafeFallback.class) {
                if (installed) return;
                installed = true;
            }
            final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                try {
                    boolean first;
                    synchronized (SafeFallback.class) {
                        first = !inHandler;
                        inHandler = true;
                    }
                    if (first) {
                        long now = System.currentTimeMillis();
                        String summary = describe(thread == null ? "?" : thread.getName(), error, now);
                        long[] times = recordCrash(app, summary, now);
                        SharedPreferences p = prefs(app);
                        int boots = liveUnhealthyBoots(p.getInt(K_BOOTS, 0), p.getLong(K_LAST_BOOT, 0), now);
                        if (shouldEnterRecovery(times, times.length, now, boots)) launchRecovery(app, summary);
                    }
                } catch (Throwable ignored) {
                    // never let the shield mask the original crash
                }
                if (previous != null) previous.uncaughtException(thread, error);
                else {
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(10);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "install failed: " + t);
        }
    }

    /**
     * Called once per HomeActivity start. True if the launcher must not start: it has died too many times, so the caller
     * opens RecoveryActivity and finishes. Otherwise counts this start as unhealthy until {@link #markHealthy}.
     * Fails open (false) if its own storage is broken, so a bad prefs file can't lock the launcher out either.
     */
    static boolean beginStartup(Context c) {
        try {
            SharedPreferences p = prefs(c);
            long now = System.currentTimeMillis();
            if (p.getBoolean(K_RESET, false)) { // "Retry" in the recovery screen: do the clean-up here, in the process that has the caches
                clearAll(c);
                resetDriveOptions(c);
                p = prefs(c);
            }
            int boots = liveUnhealthyBoots(p.getInt(K_BOOTS, 0), p.getLong(K_LAST_BOOT, 0), now);
            long[] times = parseTimes(p.getString(K_TIMES, ""));
            if (shouldEnterRecovery(times, times.length, now, boots)) {
                p.edit().putInt(K_BOOTS, 0).commit();
                return true;
            }
            p.edit().putInt(K_BOOTS, boots + 1).putLong(K_LAST_BOOT, now).commit();
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "beginStartup failed: " + t);
            return false;
        }
    }

    /** HomeActivity has been up long enough (8 s) to call it healthy. */
    static void markHealthy(Context c) {
        try {
            prefs(c).edit().putInt(K_BOOTS, 0).commit();
        } catch (Throwable t) {
            Log.w(TAG, "markHealthy failed: " + t);
        }
    }

    /** Graceful onDestroy (config change or system shutdown) must not count as an unhealthy boot. */
    static void markCleanExit(Context c) {
        try {
            SharedPreferences p = prefs(c);
            int boots = p.getInt(K_BOOTS, 0);
            if (boots > 0) p.edit().putInt(K_BOOTS, boots - 1).commit();
        } catch (Throwable t) {
            Log.w(TAG, "markCleanExit failed: " + t);
        }
    }

    /** Records a crash that was caught rather than thrown (HomeActivity's startup try/catch). */
    static void recordCrash(Context c, Throwable t) {
        try {
            long now = System.currentTimeMillis();
            recordCrash(c.getApplicationContext(), describe(Thread.currentThread().getName(), t, now), now);
        } catch (Throwable e) {
            Log.w(TAG, "recordCrash failed: " + e);
        }
    }

    /** Synchronously stores one crash; returns the stored crash times. */
    private static long[] recordCrash(Context app, String summary, long now) {
        SharedPreferences p = prefs(app);
        long[] times = appendTime(parseTimes(p.getString(K_TIMES, "")), now);
        p.edit().putString(K_TIMES, joinTimes(times)).putString(K_SUMMARY, summary).commit();
        return times;
    }

    private static String describe(String thread, Throwable t, long now) {
        return new Date(now) + " — thread \"" + thread + "\"\n" + formatCrash(t);
    }

    /** The last recorded crash (time, thread, trace), or "" if none or unreadable. */
    static String lastCrash(Context c) {
        try {
            return prefs(c).getString(K_SUMMARY, "");
        } catch (Throwable t) {
            return "";
        }
    }

    /** Starts RecoveryActivity in a task of its own. t may be null (a loop of silent deaths: nothing to show but the last record). */
    static void launchRecovery(Context c, Throwable t) {
        launchRecovery(c, t == null ? null : describe(Thread.currentThread().getName(), t, System.currentTimeMillis()));
    }

    static void launchRecovery(Context c, String summary) {
        try {
            Intent i = new Intent().setComponent(new ComponentName(c.getPackageName(), RECOVERY_ACTIVITY))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            if (summary != null) i.putExtra(EXTRA_SUMMARY, summary);
            c.getApplicationContext().startActivity(i);
        } catch (Throwable e) {
            Log.w(TAG, "launchRecovery failed: " + e);
        }
    }

    /** The head unit's own launcher, else any other Home app, else the Home-app picker, else Settings. True if something opened. */
    static boolean openStockLauncher(Context c) {
        try {
            PackageManager pm = c.getPackageManager();
            Intent stock = pm.getLaunchIntentForPackage(STOCK_LAUNCHER);
            if (stock != null && start(c, stock)) return true;
        } catch (Throwable t) {
            Log.w(TAG, "stock launch failed: " + t);
        }
        try {
            PackageManager pm = c.getPackageManager();
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> found = pm.queryIntentActivities(home, 0);
            if (found != null) {
                for (ResolveInfo ri : found) {
                    if (ri.activityInfo == null || "dev.hizpo.launcher".equals(ri.activityInfo.packageName)) continue;
                    Intent i = new Intent(home).setComponent(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
                    if (start(c, i)) return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "home query failed: " + t);
        }
        if (start(c, new Intent(Settings.ACTION_HOME_SETTINGS))) return true;
        return start(c, new Intent(Settings.ACTION_SETTINGS));
    }

    private static boolean start(Context c, Intent i) {
        try {
            c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * "Retry 206 Launcher": forgets every crash and, in case a bad 3D/map option caused them, resets the driving options.
     * Run from RecoveryActivity's process, so it also leaves a flag for HomeActivity to repeat the clean-up in its own
     * process (the one holding the cached options).
     */
    static void resetLauncherState(Context c) {
        try {
            clearAll(c);
            resetDriveOptions(c);
            prefs(c).edit().putBoolean(K_RESET, true).commit();
        } catch (Throwable t) {
            Log.w(TAG, "reset failed: " + t);
        }
    }

    private static void clearAll(Context c) {
        prefs(c).edit().clear().commit();
    }

    private static void resetDriveOptions(Context c) {
        c.getApplicationContext().getSharedPreferences("drive_options", Context.MODE_PRIVATE).edit().clear().commit();
    }
}
