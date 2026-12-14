package dev.hizpo.aa;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Actively suppresses stock Z-Link ({@code com.zjinnova.zlink}, any related {@code zlink}/{@code zjinnova}
 * packages, and the native {@code z-link} daemon) without ever uninstalling or deleting its APK.
 */
public final class ZlinkKiller {
    private static final String TAG = "206ZlinkKiller";
    static final String PRIMARY_PKG = "com.zjinnova.zlink";
    // Keep in sync with tools/aa-receiver.sh. Match complete package components,
    // so unrelated apps such as com.example.buzzlink are left alone.
    private static final String PACKAGE_PATTERN =
            "^(com[.]zjinnova|([a-z0-9_]+[.])*zlink[0-9]*)([.]|$)";
    private static final Pattern ZLINK_PACKAGE = Pattern.compile(PACKAGE_PATTERN, Pattern.CASE_INSENSITIVE);
    private static final long MIN_INTERVAL_MS = 1500L;
    private static final long FORCE_MIN_INTERVAL_MS = 500L;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "206ZlinkKiller");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicLong lastRunElapsedMs = new AtomicLong(-MIN_INTERVAL_MS);
    private static final AtomicBoolean inFlight = new AtomicBoolean(false);

    public interface Callback {
        void onComplete(boolean killedOrDisabled);
    }

    private ZlinkKiller() {}

    public static void enforceAsync(Context context, boolean force) {
        enforceAsync(context, force, null);
    }

    public static void enforceAsync(Context context, boolean force, Callback cb) {
        if (context == null) {
            if (cb != null) cb.onComplete(false);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long prev = lastRunElapsedMs.get();
        long minGap = force ? FORCE_MIN_INTERVAL_MS : MIN_INTERVAL_MS;
        if (now - prev < minGap) {
            if (cb != null) cb.onComplete(false);
            return;
        }
        if (!inFlight.compareAndSet(false, true)) {
            if (cb != null) cb.onComplete(false);
            return;
        }
        lastRunElapsedMs.set(now);
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        EXEC.execute(() -> {
            boolean changed = false;
            try {
                changed = enforceBlocking(app);
            } finally {
                lastRunElapsedMs.set(SystemClock.elapsedRealtime());
                inFlight.set(false);
            }
            if (cb != null) cb.onComplete(changed);
        });
    }

    public static boolean enforceBlocking(Context context) {
        if (context == null) return false;
        Set<String> pkgs = findZlinkPackages(context);
        boolean anyEnabled = sendShutdownAndKillBg(context, pkgs);
        boolean killedRoot = runRootSuppression(pkgs);
        return anyEnabled || killedRoot;
    }

    static boolean isZlinkPackageName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        return !pkg.regionMatches(true, 0, "dev.hizpo.", 0, "dev.hizpo.".length())
                && ZLINK_PACKAGE.matcher(pkg).find();
    }

    private static Set<String> findZlinkPackages(Context context) {
        Set<String> out = new LinkedHashSet<>();
        out.add(PRIMARY_PKG);
        try {
            PackageManager pm = context.getPackageManager();
            if (pm != null) {
                @SuppressWarnings("deprecation")
                List<ApplicationInfo> apps = pm.getInstalledApplications(
                        PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.MATCH_UNINSTALLED_PACKAGES);
                if (apps != null) {
                    for (ApplicationInfo ai : apps) {
                        if (ai != null && isZlinkPackageName(ai.packageName)) {
                            out.add(ai.packageName);
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private static boolean sendShutdownAndKillBg(Context context, Set<String> pkgs) {
        boolean anyEnabled = false;
        PackageManager pm = context.getPackageManager();
        ActivityManager am = context.getSystemService(ActivityManager.class);
        for (String pkg : pkgs) {
            try {
                if (pm != null && pm.getApplicationInfo(pkg, 0).enabled) {
                    anyEnabled = true;
                    try {
                        context.sendBroadcast(new Intent("com.zjinnova.zlink.action.DISCONNECT").setPackage(pkg));
                        context.sendBroadcast(new Intent("com.zjinnova.zlink.action.POWER_OFF").setPackage(pkg));
                    } catch (Throwable ignored) { }
                }
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { }
            if (am != null) {
                try {
                    am.killBackgroundProcesses(pkg);
                } catch (Throwable ignored) { }
            }
        }
        return anyEnabled;
    }

    private static boolean runRootSuppression(Set<String> knownPkgs) {
        StringBuilder pkgList = new StringBuilder();
        for (String pkg : knownPkgs) {
            if (pkg.matches("[a-zA-Z0-9._]+")) {
                if (pkgList.length() > 0) pkgList.append(' ');
                pkgList.append(pkg);
            }
        }
        String script =
                "changed=0; "
                        + "pids=$(pidof z-link com.zjinnova.zlink 2>/dev/null); "
                        + "if [ -n \"$pids\" ]; then changed=1; for p in $pids; do kill -9 \"$p\" >/dev/null 2>&1 || true; done; fi; "
                        + "killall -9 z-link >/dev/null 2>&1 && changed=1 || true; "
                        + "enabled=$(pm list packages -e --user 0 2>/dev/null | tr -d '\\r' | sed -n 's/^package://p' | grep -iE '"
                        + PACKAGE_PATTERN + "' | grep -iv '^dev[.]hizpo[.]'); "
                        + "pkgs=\"$enabled\"; "
                        + "for p in " + pkgList + "; do "
                        + "  if [ -n \"$(pidof \"$p\" 2>/dev/null)\" ]; then pkgs=\"$pkgs $p\"; fi; "
                        + "done; "
                        + "for p in $(printf '%s\\n' $pkgs | sort -u); do "
                        + "  [ -n \"$p\" ] || continue; "
                        + "  changed=1; "
                        + "  for pid in $(pidof \"$p\" 2>/dev/null); do kill -9 \"$pid\" >/dev/null 2>&1 || true; done; "
                        + "  am force-stop \"$p\" >/dev/null 2>&1 || true; "
                        + "  pm disable-user --user 0 \"$p\" >/dev/null 2>&1 || pm disable --user 0 \"$p\" >/dev/null 2>&1 || true; "
                        + "done; "
                        + "setprop zj.phonelink.type none >/dev/null 2>&1 || true; "
                        + "setprop rw.zlink.conn.bg false >/dev/null 2>&1 || true; "
                        + "if [ \"$changed\" -eq 1 ]; then echo KILLED; fi";
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", script).redirectErrorStream(true).start();
            try { p.getOutputStream().close(); } catch (IOException ignored) { }
            if (!p.waitFor(4, TimeUnit.SECONDS)) {
                Log.w(TAG, "su zlink suppression timed out");
                p.destroyForcibly();
                return false;
            }
            StringBuilder out = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            boolean killed = out.toString().contains("KILLED");
            if (killed) {
                Log.w(TAG, "Stopped/disabled active Z-Link process or package");
            }
            return killed;
        } catch (Throwable t) {
            Log.d(TAG, "su zlink suppression unavailable: " + t.getMessage());
            return false;
        } finally {
            if (p != null) p.destroyForcibly();
        }
    }
}
