package dev.hizpo.launcher;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;

import java.io.UnsupportedEncodingException;
import java.lang.reflect.Type;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Universal navigation search controller:
 * <ul>
 *   <li>Installed navigation app registry and background intent probing.</li>
 *   <li>Pure-Java URI builder per navigation app (free-text queries and coordinate deep links).</li>
 *   <li>Sticky preferred navigation app, saved places (Home, Work, favorites), and capped recents (12).</li>
 *   <li>Voice search trigger routing to Android Auto voice or system voice command.</li>
 * </ul>
 */
final class UniversalSearch {
    private UniversalSearch() {}

    private static final String TAG = "206Search";

    static final String PREFS_HOME = "home";
    static final String KEY_PREFERRED_NAV = "preferredNavPkg";
    static final String KEY_HOME = "navHome";
    static final String KEY_WORK = "navWork";
    static final String KEY_FAVORITES = "navFavorites";
    static final String KEY_RECENTS = "navRecents";

    static final int MAX_RECENTS = 12;
    static final int MAX_FAVORITES = 8;
    static final int NAV_ICON_PX = 48;
    static final int NAV_ICON_CORNER = 12;
    static final int AA_VOICE_KEYCODE = AndroidAuto.KEY_VOICE;
    static final int AA_NAV_KEYCODE = AndroidAuto.KEY_NAV;
    private static final double DEDUPE_RADIUS_M = 100.0;

    static final String PKG_ANDROID_AUTO = "android_auto";
    static final String PKG_GOOGLE_MAPS = "com.google.android.apps.maps";
    static final String PKG_WAZE = "com.waze";
    static final String PKG_OSMAND = "net.osmand";
    static final String PKG_OSMAND_PLUS = "net.osmand.plus";
    static final String PKG_OSMAND_DEV = "net.osmand.dev";
    static final String PKG_ORGANIC_MAPS = "app.organicmaps";
    static final String PKG_COMAPS = "app.comaps";
    static final String PKG_MAGIC_EARTH = "com.generalmagic.magicearth";
    static final String PKG_HERE_WEGO = "com.here.app.maps";
    static final String PKG_TOMTOM_GO = "com.tomtom.gplay.navapp";
    static final String PKG_SYGIC = "com.sygic.aura";
    static final String PKG_YANDEX_NAVI = "ru.yandex.yandexnavi";
    static final String PKG_NAVITEL = "com.navitel";

    static final class NavSpec {
        final String pkg;
        final String defaultLabel;
        final boolean offlineCapable;
        final int priority;

        NavSpec(String pkg, String defaultLabel, boolean offlineCapable, int priority) {
            this.pkg = pkg;
            this.defaultLabel = defaultLabel;
            this.offlineCapable = offlineCapable;
            this.priority = priority;
        }
    }

    static final List<NavSpec> KNOWN_SPECS = Collections.unmodifiableList(Arrays.asList(
            new NavSpec(PKG_OSMAND, "OsmAnd", true, 10),
            new NavSpec(PKG_OSMAND_PLUS, "OsmAnd+", true, 11),
            new NavSpec(PKG_OSMAND_DEV, "OsmAnd Dev", true, 12),
            new NavSpec(PKG_ORGANIC_MAPS, "Organic Maps", true, 20),
            new NavSpec(PKG_COMAPS, "CoMaps", true, 21),
            new NavSpec(PKG_MAGIC_EARTH, "Magic Earth", true, 30),
            new NavSpec(PKG_HERE_WEGO, "HERE WeGo", true, 40),
            new NavSpec(PKG_TOMTOM_GO, "TomTom GO", true, 50),
            new NavSpec(PKG_SYGIC, "Sygic", true, 60),
            new NavSpec(PKG_NAVITEL, "Navitel", true, 65),
            new NavSpec(PKG_GOOGLE_MAPS, "Maps", false, 70),
            new NavSpec(PKG_WAZE, "Waze", false, 80),
            new NavSpec(PKG_YANDEX_NAVI, "Yandex Navi", false, 90)
    ));

    private static final Map<String, NavSpec> SPEC_BY_PKG = buildSpecMap();
    private static final Set<String> IGNORED_PACKAGES = new HashSet<>(Arrays.asList(
            "com.android.chrome",
            "com.android.browser",
            "org.mozilla.firefox",
            "com.microsoft.emmx",
            "com.opera.browser",
            "com.opera.mini.native"
    ));

    private static Map<String, NavSpec> buildSpecMap() {
        Map<String, NavSpec> m = new HashMap<>();
        for (NavSpec spec : KNOWN_SPECS) m.put(spec.pkg, spec);
        return Collections.unmodifiableMap(m);
    }

    static final class NavTarget {
        final String pkg;
        final String label;
        final String activity;
        final boolean offlineCapable;
        final boolean isOnlinePhone;
        final Bitmap icon;

        NavTarget(String pkg, String label, String activity, boolean offlineCapable, Bitmap icon) {
            this(pkg, label, activity, offlineCapable, false, icon);
        }

        NavTarget(String pkg, String label, String activity, boolean offlineCapable,
                  boolean isOnlinePhone, Bitmap icon) {
            this.pkg = pkg;
            this.label = label;
            this.activity = activity;
            this.offlineCapable = offlineCapable;
            this.isOnlinePhone = isOnlinePhone;
            this.icon = icon;
        }
    }

    static final class Place {
        String id = "";
        String label = "";
        String address = "";
        Double lat;
        Double lon;
        String navPkg = "";
        long updatedMs;

        Place() {}

        Place(String id, String label, String address, Double lat, Double lon, String navPkg, long updatedMs) {
            this.id = id == null ? "" : id;
            this.label = label == null ? "" : label.trim();
            this.address = address == null ? "" : address.trim();
            this.lat = lat;
            this.lon = lon;
            this.navPkg = navPkg == null ? "" : navPkg;
            this.updatedMs = updatedMs;
        }

        boolean hasCoords() {
            return lat != null && lon != null && UniversalSearch.hasCoords(lat, lon);
        }

        double latOrNaN() {
            return hasCoords() ? lat : Double.NaN;
        }

        double lonOrNaN() {
            return hasCoords() ? lon : Double.NaN;
        }

        String subtitle() {
            if (!address.isEmpty()) return address;
            if (hasCoords()) {
                return formatCoord(lat) + ", " + formatCoord(lon);
            }
            return "Saved search";
        }

        Place copy() {
            return new Place(id, label, address, lat, lon, navPkg, updatedMs);
        }
    }

    // ---- Registry & Detection ------------------------------------------------------------------

    static boolean isKnownNavPackage(String pkg) {
        if (pkg == null || pkg.isEmpty() || IGNORED_PACKAGES.contains(pkg)) return false;
        if (PKG_ANDROID_AUTO.equals(pkg)) return true;
        if (SPEC_BY_PKG.containsKey(pkg)) return true;
        return pkg.startsWith(PKG_ORGANIC_MAPS + ".") || pkg.startsWith("com.nng.igo.");
    }

    static boolean isOfflineCapable(String pkg) {
        if (pkg == null || pkg.isEmpty() || PKG_ANDROID_AUTO.equals(pkg)) return false;
        NavSpec spec = SPEC_BY_PKG.get(pkg);
        if (spec != null) return spec.offlineCapable;
        return pkg.startsWith(PKG_ORGANIC_MAPS + ".") || pkg.startsWith("com.nng.igo.");
    }

    static String displayNameForPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "Maps";
        if (PKG_ANDROID_AUTO.equals(pkg)) return "Android Auto (Phone)";
        NavSpec spec = SPEC_BY_PKG.get(pkg);
        if (spec != null) return spec.defaultLabel;
        if (pkg.startsWith(PKG_ORGANIC_MAPS + ".")) return "Organic Maps";
        if (pkg.startsWith("com.nng.igo.")) return "iGO";
        int lastDot = pkg.lastIndexOf('.');
        return lastDot >= 0 && lastDot < pkg.length() - 1 ? pkg.substring(lastDot + 1) : pkg;
    }

    private static int priorityForPackage(String pkg) {
        if (PKG_ANDROID_AUTO.equals(pkg)) return 0;
        NavSpec spec = SPEC_BY_PKG.get(pkg);
        if (spec != null) return spec.priority;
        if (pkg != null && pkg.startsWith(PKG_ORGANIC_MAPS + ".")) return 22;
        if (pkg != null && pkg.startsWith("com.nng.igo.")) return 66;
        return 1000;
    }

    private static final Object DETECT_LOCK = new Object();
    private static volatile List<NavTarget> cachedTargets = Collections.emptyList();
    private static volatile boolean detectInFlight;
    private static final List<Consumer<List<NavTarget>>> PENDING_DETECT = new ArrayList<>();

    static List<NavTarget> cachedNavApps() {
        return cachedTargets;
    }

    /** Probes installed navigation apps on a background thread and delivers results on the main thread. */
    static void detectNavAppsAsync(Context context, boolean forceRefresh, Consumer<List<NavTarget>> callback) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        synchronized (DETECT_LOCK) {
            if (!forceRefresh && !cachedTargets.isEmpty()) {
                List<NavTarget> ready = cachedTargets;
                if (callback != null) {
                    if (Looper.myLooper() == Looper.getMainLooper()) callback.accept(ready);
                    else main.post(() -> callback.accept(ready));
                }
                return;
            }
            if (callback != null) PENDING_DETECT.add(callback);
            if (detectInFlight) return;
            detectInFlight = true;
        }

        new Thread(() -> {
            List<NavTarget> detected = detectNavApps(app);
            List<Consumer<List<NavTarget>>> waiters;
            synchronized (DETECT_LOCK) {
                cachedTargets = detected;
                detectInFlight = false;
                waiters = new ArrayList<>(PENDING_DETECT);
                PENDING_DETECT.clear();
            }
            main.post(() -> {
                for (Consumer<List<NavTarget>> cb : waiters) cb.accept(detected);
            });
        }, "NavDetect").start();
    }

    /** Synchronously probes installed navigation apps. Call off the main thread. */
    static List<NavTarget> detectNavApps(Context context) {
        if (context == null) return Collections.emptyList();
        PackageManager pm = context.getPackageManager();
        if (pm == null) return Collections.emptyList();

        String selfPkg = context.getPackageName();
        Map<String, ResolveInfo> byPkg = new LinkedHashMap<>();
        Set<String> googleNavCapable = new HashSet<>();

        String[] probeUris = {
                "geo:0,0?q=test",
                "google.navigation:q=0,0",
                "waze://?q=test",
                "om://map?ll=0,0",
                "magicearth://?q=test"
        };

        for (int i = 0; i < probeUris.length; i++) {
            Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse(probeUris[i]));
            List<ResolveInfo> resolved;
            try {
                resolved = pm.queryIntentActivities(probe, 0);
            } catch (RuntimeException e) {
                continue;
            }
            if (resolved == null) continue;
            for (ResolveInfo ri : resolved) {
                if (ri == null || ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || pkg.isEmpty() || pkg.equals(selfPkg) || IGNORED_PACKAGES.contains(pkg)) {
                    continue;
                }
                if (i == 1) googleNavCapable.add(pkg);
                if (!byPkg.containsKey(pkg)) {
                    byPkg.put(pkg, ri);
                }
            }
        }

        List<NavTarget> out = new ArrayList<>();
        if (AndroidAuto.installed(context) || isAndroidAutoConnected()) {
            out.add(new NavTarget(PKG_ANDROID_AUTO, displayNameForPackage(PKG_ANDROID_AUTO),
                    "", false, true, loadAndroidAutoIcon(context)));
        }

        Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        for (Map.Entry<String, ResolveInfo> entry : byPkg.entrySet()) {
            String pkg = entry.getKey();
            if (!isKnownNavPackage(pkg) && !googleNavCapable.contains(pkg)) continue;

            ResolveInfo ri = entry.getValue();
            CharSequence rawLabel = null;
            try {
                rawLabel = ri.loadLabel(pm);
            } catch (RuntimeException ignored) {}
            String label = rawLabel == null ? "" : rawLabel.toString().trim();
            if (label.isEmpty() || label.equals(pkg)) {
                label = displayNameForPackage(pkg);
            } else if (PKG_GOOGLE_MAPS.equals(pkg) && label.equalsIgnoreCase("Google Maps")) {
                label = "Maps";
            }

            Bitmap icon = loadRoundedIcon(pm, ri, iconPaint);
            String activity = ri.activityInfo != null && ri.activityInfo.name != null ? ri.activityInfo.name : "";
            out.add(new NavTarget(pkg, label, activity, isOfflineCapable(pkg), false, icon));
        }

        out.sort(Comparator
                .comparingInt((NavTarget t) -> t.isOnlinePhone ? 0 : 1)
                .thenComparingInt(t -> priorityForPackage(t.pkg))
                .thenComparing(t -> t.label, String.CASE_INSENSITIVE_ORDER));
        return Collections.unmodifiableList(out);
    }

    private static Bitmap loadAndroidAutoIcon(Context context) {
        try {
            Bitmap src = BitmapFactory.decodeResource(context.getResources(), R.drawable.android_auto);
            if (src == null) return null;
            Bitmap half = src.getWidth() > NAV_ICON_PX * 2
                    ? Bitmap.createScaledBitmap(src, 64, 64, true)
                    : src;
            Bitmap scaled = Bitmap.createScaledBitmap(half, NAV_ICON_PX, NAV_ICON_PX, true);
            if (half != src && half != scaled) half.recycle();
            if (src != scaled) src.recycle();
            return scaled;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Bitmap loadRoundedIcon(PackageManager pm, ResolveInfo ri, Paint paint) {
        try {
            Drawable d = ri.loadIcon(pm);
            if (d == null) return null;
            Bitmap square = Bitmap.createBitmap(NAV_ICON_PX, NAV_ICON_PX, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, NAV_ICON_PX, NAV_ICON_PX);
            d.draw(new Canvas(square));

            Bitmap rounded = Bitmap.createBitmap(NAV_ICON_PX, NAV_ICON_PX, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(rounded);
            paint.setShader(new BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
            c.drawRoundRect(new RectF(0, 0, NAV_ICON_PX, NAV_ICON_PX), NAV_ICON_CORNER, NAV_ICON_CORNER, paint);
            paint.setShader(null);
            square.recycle();
            return rounded;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---- Pure-Java URI Builder -----------------------------------------------------------------

    static boolean hasCoords(double lat, double lon) {
        return Double.isFinite(lat) && Double.isFinite(lon)
                && lat >= -90.0 && lat <= 90.0
                && lon >= -180.0 && lon <= 180.0
                && !(lat == 0.0 && lon == 0.0);
    }

    static String formatCoord(double v) {
        String s = String.format(Locale.US, "%.6f", v);
        if (s.equals("-0.000000")) return "0.0";
        int dot = s.indexOf('.');
        if (dot < 0) return s;
        int end = s.length();
        while (end > dot + 2 && s.charAt(end - 1) == '0') end--;
        return s.substring(0, end);
    }

    static String encode(String s) {
        if (s == null || s.isEmpty()) return "";
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 unavailable", e);
        }
    }

    /**
     * Pure-Java navigation URI builder (testable on JVM without Android framework).
     * When valid coordinates are provided, prefers exact coordinate navigation URIs; otherwise builds
     * a URL-encoded free-text query URI tailored to {@code pkg} with a generic {@code geo:} fallback.
     */
    static String buildUri(String pkg, String query, double lat, double lon) {
        String q = query == null ? "" : query.trim();
        boolean coords = hasCoords(lat, lon);
        if (!coords && q.isEmpty()) return null;

        String p = pkg == null ? "" : pkg.trim();
        String latStr = coords ? formatCoord(lat) : "";
        String lonStr = coords ? formatCoord(lon) : "";
        String coordPair = coords ? latStr + "," + lonStr : "";
        String encQ = q.isEmpty() ? "" : encode(q);

        if (PKG_GOOGLE_MAPS.equals(p)) {
            return coords
                    ? "google.navigation:q=" + coordPair + "&mode=d"
                    : "geo:0,0?q=" + encQ;
        }

        if (PKG_WAZE.equals(p)) {
            return coords
                    ? "waze://?ll=" + coordPair + "&navigate=yes"
                    : "waze://?q=" + encQ + "&navigate=yes";
        }

        if (PKG_OSMAND.equals(p) || PKG_OSMAND_PLUS.equals(p) || PKG_OSMAND_DEV.equals(p)) {
            if (coords) {
                return "geo:" + coordPair + "?q=" + coordPair + (encQ.isEmpty() ? "" : "(" + encQ + ")");
            }
            return "geo:0,0?q=" + encQ;
        }

        if (PKG_ORGANIC_MAPS.equals(p) || p.startsWith(PKG_ORGANIC_MAPS + ".") || PKG_COMAPS.equals(p)) {
            if (coords) {
                return "om://map?ll=" + coordPair + (encQ.isEmpty() ? "" : "&n=" + encQ);
            }
            return "geo:0,0?q=" + encQ;
        }

        if (PKG_MAGIC_EARTH.equals(p)) {
            if (coords) {
                return "magicearth://?drive_to&lat=" + latStr + "&lon=" + lonStr
                        + (encQ.isEmpty() ? "" : "&name=" + encQ);
            }
            return "magicearth://?q=" + encQ;
        }

        if (PKG_HERE_WEGO.equals(p)) {
            if (coords) {
                return "https://share.here.com/r/" + coordPair + (encQ.isEmpty() ? "" : "," + encQ) + "?m=d";
            }
            return "geo:0,0?q=" + encQ;
        }

        if (PKG_TOMTOM_GO.equals(p)) {
            return coords ? "geo:" + coordPair : "geo:0,0?q=" + encQ;
        }

        if (PKG_SYGIC.equals(p)) {
            if (coords) {
                return "com.sygic.aura://coordinate|" + lonStr + "|" + latStr + "|drive";
            }
            return "geo:0,0?q=" + encQ;
        }

        if (PKG_YANDEX_NAVI.equals(p)) {
            if (coords) {
                return "yandexnavi://build_route_on_map?lat_to=" + latStr + "&lon_to=" + lonStr;
            }
            return "geo:0,0?q=" + encQ;
        }

        // Generic RFC 5870 / Android geo: fallback
        if (coords) {
            return "geo:" + coordPair + "?q=" + coordPair + (encQ.isEmpty() ? "" : "(" + encQ + ")");
        }
        return "geo:0,0?q=" + encQ;
    }

    static Intent buildLaunchIntent(String pkg, String query, double lat, double lon) {
        String uri = buildUri(pkg, query, lat, lon);
        if (uri == null || uri.isEmpty()) return null;
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (pkg != null && !pkg.trim().isEmpty()) {
            intent.setPackage(pkg.trim());
        }
        return intent;
    }

    /**
     * Launches navigation to coordinates or free-text query in {@code pkg}, falling back to generic
     * {@code geo:} chooser if the targeted package fails to resolve. When {@code pkg} is
     * {@link #PKG_ANDROID_AUTO}, routes to Android Auto Voice ({@code 1500}) or Navigation
     * ({@code 1504}) if Android Auto is connected, or opens Android Auto so the phone can connect.
     */
    static boolean launch(Context context, String pkg, String query, double lat, double lon) {
        if (context == null) return false;
        if (PKG_ANDROID_AUTO.equals(pkg)) {
            return launchAndroidAuto(context, query, lat, lon);
        }
        Intent intent = buildLaunchIntent(pkg, query, lat, lon);
        if (intent == null) return false;
        try {
            context.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            if (pkg != null && !pkg.trim().isEmpty()) {
                String genericUri = buildUri(null, query, lat, lon);
                if (genericUri != null) {
                    try {
                        context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(genericUri))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        return true;
                    } catch (ActivityNotFoundException | SecurityException ignored) {
                    }
                }
            }
            Log.w(TAG, "Failed to launch nav pkg=" + pkg + ": " + e);
            return false;
        }
    }

    static boolean launchAndroidAuto(Context context, String query, double lat, double lon) {
        if (context == null) return false;
        if (isAndroidAutoConnected()) {
            boolean hasQuery = (query != null && !query.trim().isEmpty()) || hasCoords(lat, lon);
            AndroidAuto.sendMediaKey(context, hasQuery ? AA_VOICE_KEYCODE : AA_NAV_KEYCODE);
            if (!hasQuery) AndroidAuto.open(context);
            return true;
        }
        return AndroidAuto.open(context);
    }

    // ---- Sticky Preferred Nav App --------------------------------------------------------------

    static String getPreferredNavPkg(Context context) {
        if (context == null) return "";
        SharedPreferences prefs = context.getSharedPreferences(PREFS_HOME, Context.MODE_PRIVATE);
        return prefs.getString(KEY_PREFERRED_NAV, "");
    }

    static void setPreferredNavPkg(Context context, String pkg) {
        if (context == null) return;
        String clean = pkg == null ? "" : pkg.trim();
        context.getSharedPreferences(PREFS_HOME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PREFERRED_NAV, clean)
                .apply();
    }

    static String systemNavPackage(Context context) {
        if (context == null) return "";
        try {
            String p = Settings.System.getString(context.getContentResolver(), "navigation_packagename");
            return p == null ? "" : p.trim();
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** Resolves the active navigation package: phone Android Auto first by default, else saved/system/offline-first. */
    static String pickDefaultNavPkg(List<String> installedPkgs, String systemNavPkg, String savedPreferredPkg) {
        return pickDefaultNavPkg(installedPkgs, systemNavPkg, savedPreferredPkg, false);
    }

    static String pickDefaultNavPkg(List<String> installedPkgs, String systemNavPkg,
                                    String savedPreferredPkg, boolean aaConnected) {
        if (installedPkgs == null || installedPkgs.isEmpty()) return "";
        boolean hasAA = installedPkgs.contains(PKG_ANDROID_AUTO);
        boolean hasSaved = savedPreferredPkg != null && !savedPreferredPkg.isEmpty()
                && installedPkgs.contains(savedPreferredPkg);
        if (hasSaved) {
            // When Android Auto is connected, prefer phone AA unless the user explicitly picked a local offline app.
            if (aaConnected && hasAA && !PKG_ANDROID_AUTO.equals(savedPreferredPkg)
                    && !isOfflineCapable(savedPreferredPkg)) {
                return PKG_ANDROID_AUTO;
            }
            return savedPreferredPkg;
        }
        if (hasAA) {
            return PKG_ANDROID_AUTO;
        }
        if (systemNavPkg != null && !systemNavPkg.isEmpty() && installedPkgs.contains(systemNavPkg)) {
            return systemNavPkg;
        }
        String bestOffline = null;
        int bestOfflinePriority = Integer.MAX_VALUE;
        for (String p : installedPkgs) {
            if (isOfflineCapable(p)) {
                int prio = priorityForPackage(p);
                if (prio < bestOfflinePriority) {
                    bestOfflinePriority = prio;
                    bestOffline = p;
                }
            }
        }
        if (bestOffline != null) return bestOffline;
        return installedPkgs.get(0);
    }

    static String resolvePreferredNavPkg(Context context, List<NavTarget> installed) {
        List<String> pkgs = new ArrayList<>(installed.size());
        for (NavTarget t : installed) pkgs.add(t.pkg);
        return pickDefaultNavPkg(pkgs, systemNavPackage(context), getPreferredNavPkg(context),
                isAndroidAutoConnected());
    }

    // ---- Voice Search Trigger ------------------------------------------------------------------

    static boolean isAndroidAutoConnected() {
        return AndroidAuto.isConnected();
    }

    /**
     * Triggers voice search: Android Auto Voice ({@code AndroidAuto.sendMediaKey(c, 1500)}) when
     * Android Auto is connected, else {@link Intent#ACTION_VOICE_COMMAND}.
     */
    static boolean triggerVoiceSearch(Context context) {
        return triggerVoiceSearch(context, isAndroidAutoConnected());
    }

    static boolean triggerVoiceSearch(Context context, boolean aaConnected) {
        if (context == null) return false;
        if (aaConnected) {
            AndroidAuto.sendMediaKey(context, AA_VOICE_KEYCODE);
            return true;
        }
        try {
            context.startActivity(new Intent(Intent.ACTION_VOICE_COMMAND)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "No handler for ACTION_VOICE_COMMAND: " + e);
            return false;
        }
    }

    // ---- Saved Places & Recents Store ----------------------------------------------------------

    static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double r = 6_371_000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    /**
     * Persists Home, Work, Favorites (up to 8), and Recents (up to 12, deduplicated) as Gson JSON
     * in SharedPreferences {@code "home"}. Use the no-arg constructor for pure-JVM unit tests.
     */
    static final class PlaceStore {
        private static final Gson GSON = new Gson();
        private static final Type LIST_TYPE = new TypeToken<List<Place>>() {}.getType();

        private static PlaceStore shared;

        static synchronized PlaceStore shared(Context context) {
            if (shared == null) shared = new PlaceStore(context.getApplicationContext());
            return shared;
        }

        private final SharedPreferences prefs;
        private Place home;
        private Place work;
        private final List<Place> favorites = new ArrayList<>();
        private final List<Place> recents = new ArrayList<>();

        PlaceStore() {
            this.prefs = null;
        }

        PlaceStore(SharedPreferences prefs) {
            this.prefs = prefs;
            load();
        }

        PlaceStore(Context context) {
            this(context.getSharedPreferences(PREFS_HOME, Context.MODE_PRIVATE));
        }

        private synchronized void load() {
            if (prefs == null) return;
            home = fromJson(prefs.getString(KEY_HOME, null));
            work = fromJson(prefs.getString(KEY_WORK, null));
            favorites.clear();
            favorites.addAll(listFromJson(prefs.getString(KEY_FAVORITES, null)));
            recents.clear();
            recents.addAll(listFromJson(prefs.getString(KEY_RECENTS, null)));
            while (recents.size() > MAX_RECENTS) {
                recents.remove(recents.size() - 1);
            }
        }

        static String toJson(Place place) {
            return place == null ? "" : GSON.toJson(place);
        }

        static Place fromJson(String json) {
            if (json == null || json.trim().isEmpty()) return null;
            try {
                Place p = GSON.fromJson(json, Place.class);
                if (p == null) return null;
                if (p.id == null) p.id = "";
                if (p.label == null) p.label = "";
                if (p.address == null) p.address = "";
                if (p.navPkg == null) p.navPkg = "";
                return p;
            } catch (JsonSyntaxException e) {
                return null;
            }
        }

        static String listToJson(List<Place> list) {
            return GSON.toJson(list == null ? Collections.emptyList() : list, LIST_TYPE);
        }

        static List<Place> listFromJson(String json) {
            if (json == null || json.trim().isEmpty()) return Collections.emptyList();
            try {
                List<Place> parsed = GSON.fromJson(json, LIST_TYPE);
                if (parsed == null) return Collections.emptyList();
                List<Place> out = new ArrayList<>(parsed.size());
                for (Place p : parsed) {
                    if (p == null) continue;
                    if (p.id == null) p.id = "";
                    if (p.label == null) p.label = "";
                    if (p.address == null) p.address = "";
                    if (p.navPkg == null) p.navPkg = "";
                    if (!p.label.isEmpty() || p.hasCoords()) out.add(p);
                }
                return out;
            } catch (JsonSyntaxException e) {
                return Collections.emptyList();
            }
        }

        synchronized Place getHome() {
            return home == null ? null : home.copy();
        }

        synchronized void setHome(Place p) {
            if (p == null || (p.label.trim().isEmpty() && !p.hasCoords())) {
                clearHome();
                return;
            }
            Place copy = p.copy();
            copy.id = "home";
            if (copy.label.isEmpty()) copy.label = "Home";
            if (copy.updatedMs <= 0) copy.updatedMs = System.currentTimeMillis();
            home = copy;
            persistPlace(KEY_HOME, home);
        }

        synchronized void clearHome() {
            home = null;
            persistPlace(KEY_HOME, null);
        }

        synchronized Place getWork() {
            return work == null ? null : work.copy();
        }

        synchronized void setWork(Place p) {
            if (p == null || (p.label.trim().isEmpty() && !p.hasCoords())) {
                clearWork();
                return;
            }
            Place copy = p.copy();
            copy.id = "work";
            if (copy.label.isEmpty()) copy.label = "Work";
            if (copy.updatedMs <= 0) copy.updatedMs = System.currentTimeMillis();
            work = copy;
            persistPlace(KEY_WORK, work);
        }

        synchronized void clearWork() {
            work = null;
            persistPlace(KEY_WORK, null);
        }

        synchronized List<Place> getFavorites() {
            List<Place> out = new ArrayList<>(favorites.size());
            for (Place p : favorites) out.add(p.copy());
            return out;
        }

        synchronized void addFavorite(Place p) {
            if (p == null || (p.label.trim().isEmpty() && !p.hasCoords())) return;
            Place copy = p.copy();
            if (copy.updatedMs <= 0) copy.updatedMs = System.currentTimeMillis();
            for (int i = favorites.size() - 1; i >= 0; i--) {
                if (isDuplicate(favorites.get(i), copy)) {
                    copy = mergePlaces(favorites.get(i), copy);
                    favorites.remove(i);
                }
            }
            favorites.add(0, copy);
            while (favorites.size() > MAX_FAVORITES) {
                favorites.remove(favorites.size() - 1);
            }
            persistList(KEY_FAVORITES, favorites);
        }

        synchronized void removeFavorite(int index) {
            if (index < 0 || index >= favorites.size()) return;
            favorites.remove(index);
            persistList(KEY_FAVORITES, favorites);
        }

        synchronized List<Place> getRecents() {
            List<Place> out = new ArrayList<>(recents.size());
            for (Place p : recents) out.add(p.copy());
            return out;
        }

        synchronized void addRecent(Place p) {
            if (p == null || (p.label.trim().isEmpty() && !p.hasCoords())) return;
            Place copy = p.copy();
            if (copy.label.isEmpty() && copy.hasCoords()) {
                copy.label = formatCoord(copy.lat) + ", " + formatCoord(copy.lon);
            }
            if (copy.updatedMs <= 0) copy.updatedMs = System.currentTimeMillis();
            for (int i = recents.size() - 1; i >= 0; i--) {
                if (isDuplicate(recents.get(i), copy)) {
                    copy = mergePlaces(recents.get(i), copy);
                    recents.remove(i);
                }
            }
            recents.add(0, copy);
            while (recents.size() > MAX_RECENTS) {
                recents.remove(recents.size() - 1);
            }
            persistList(KEY_RECENTS, recents);
        }

        synchronized void removeRecent(int index) {
            if (index < 0 || index >= recents.size()) return;
            recents.remove(index);
            persistList(KEY_RECENTS, recents);
        }

        synchronized void clearRecents() {
            if (recents.isEmpty()) return;
            recents.clear();
            persistList(KEY_RECENTS, recents);
        }

        private static boolean isDuplicate(Place existing, Place incoming) {
            String a = normalizeLabel(existing.label);
            String b = normalizeLabel(incoming.label);
            boolean bothCoords = existing.hasCoords() && incoming.hasCoords();
            if (bothCoords) {
                boolean near = distanceMeters(existing.lat, existing.lon, incoming.lat, incoming.lon) <= DEDUPE_RADIUS_M;
                if (!near) return false;
                return a.equals(b) || a.isEmpty() || b.isEmpty();
            }
            return !a.isEmpty() && a.equals(b);
        }

        private static Place mergePlaces(Place older, Place newer) {
            Place merged = newer.copy();
            if (!merged.hasCoords() && older.hasCoords()) {
                merged.lat = older.lat;
                merged.lon = older.lon;
            }
            if (merged.address.isEmpty() && !older.address.isEmpty()) {
                merged.address = older.address;
            }
            if (merged.navPkg.isEmpty() && !older.navPkg.isEmpty()) {
                merged.navPkg = older.navPkg;
            }
            return merged;
        }

        private static String normalizeLabel(String s) {
            return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
        }

        private void persistPlace(String key, Place place) {
            if (prefs == null) return;
            SharedPreferences.Editor ed = prefs.edit();
            if (place == null) ed.remove(key);
            else ed.putString(key, toJson(place));
            ed.apply();
        }

        private void persistList(String key, List<Place> list) {
            if (prefs == null) return;
            prefs.edit().putString(key, listToJson(list)).apply();
        }
    }
}
