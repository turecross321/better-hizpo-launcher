package dev.hizpo.companion;

import android.content.Context;
import android.net.Network;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Local offline APK vault storing the last 3 known-good builds of {@code launcher} and
 * {@code aa-receiver} on the phone for 1-tap offline rollback over local Wi-Fi ADB.
 */
public final class RollbackVault {
    private static final int MAX_KEEP = 3;
    private final File rootDir;
    private final OkHttpClient http = new OkHttpClient();

    public static final class Entry {
        public final String target;
        public final String buildId;
        public final File file;
        public final long sizeBytes;
        public final long savedAtMs;

        Entry(String target, String buildId, File file) {
            this.target = target;
            this.buildId = buildId;
            this.file = file;
            this.sizeBytes = file.length();
            this.savedAtMs = file.lastModified();
        }
    }

    public RollbackVault(Context ctx) {
        this.rootDir = new File(ctx.getApplicationContext().getFilesDir(), "rollback");
        this.rootDir.mkdirs();
    }

    public File cacheBuildApk(Prefs prefs, String buildId, String target) throws IOException {
        File dir = new File(rootDir, target);
        dir.mkdirs();
        File dst = new File(dir, buildId + ".apk");
        if (dst.exists() && dst.length() > 0) return dst;

        String url = prefs.getBridgeUrl() + "/api/builds/" + buildId + "/apk/" + target;
        Request req = prefs.applyAuthHeaders(new Request.Builder().url(url)).build();
        try (Response resp = http.newCall(req).execute()) {
            if (!resp.isSuccessful()) throw new IOException("HTTP " + resp.code());
            ResponseBody body = resp.body();
            if (body == null) throw new IOException("Empty APK body");
            File tmp = new File(dir, buildId + ".tmp");
            try (InputStream in = body.byteStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
            if (!tmp.renameTo(dst)) throw new IOException("Failed to finalize cached APK");
        }
        pruneOld(dir);
        return dst;
    }

    public List<Entry> list(String target) {
        File dir = new File(rootDir, target);
        File[] files = dir.listFiles((d, name) -> name.endsWith(".apk"));
        List<Entry> out = new ArrayList<>();
        if (files == null) return out;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (File f : files) {
            String id = f.getName().substring(0, f.getName().length() - 4);
            out.add(new Entry(target, id, f));
        }
        return out;
    }

    public String restoreOffline(WifiTracker wifiTracker, Prefs prefs, Entry entry) throws IOException {
        String huIp = wifiTracker.resolveHeadUnitIp(prefs);
        if (huIp == null || huIp.isEmpty()) {
            throw new IOException("Not connected to head unit Wi-Fi (no gateway IP)");
        }
        Network wifiNet = wifiTracker.getWifiNetwork();
        String remoteApk = "/data/local/tmp/rollback-" + entry.target + ".apk";
        try (AdbRollbackClient adb = new AdbRollbackClient(wifiNet, huIp, 5555)) {
            adb.pushFile(entry.file, remoteApk);
            String installOut = adb.shell("pm install -r -d " + remoteApk + " && rm -f " + remoteApk);
            if ("launcher".equals(entry.target)) {
                adb.shell("cmd package compile -m speed -f dev.hizpo.launcher");
                adb.shell("am force-stop dev.hizpo.launcher && am start -a android.intent.action.MAIN -c android.intent.category.HOME -n dev.hizpo.launcher/.HomeActivity");
            } else if ("aa-receiver".equals(entry.target)) {
                adb.shell("pm disable-user --user 0 com.zjinnova.zlink");
                adb.shell("am force-stop dev.hizpo.aa && am start-foreground-service -n dev.hizpo.aa/.AaService");
            }
            return installOut.trim();
        }
    }

    private static void pruneOld(File dir) {
        File[] files = dir.listFiles((d, name) -> name.endsWith(".apk"));
        if (files == null || files.length <= MAX_KEEP) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (int i = MAX_KEEP; i < files.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            files[i].delete();
        }
    }
}
