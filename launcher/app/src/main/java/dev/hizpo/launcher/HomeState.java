package dev.hizpo.launcher;

import android.content.SharedPreferences;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Objects;

/**
 * What the home screen shows of the car: the events from CarSource (type, value strings) turned
 * into fields. apply() says what changed, as a bit mask, so that only those views redraw.
 * Doors, lamps and speed are the car's own business (CarStageView) and are not kept here.
 */
final class HomeState {
    static final int NIGHT = 1, REVERSE = 2, TRIP = 4, TEMP = 8, HEADING = 16, MEDIA = 32, LINK = 64,
            WIFI = 128, ADB = 256, PREFS = 512;
    static final int NONE = Integer.MIN_VALUE;
    static final String DEFAULT_PLATE = "206 CC";
    static final int DEFAULT_RIDE = -45, RIDE_MIN = -80, RIDE_MAX = 40;

    static final class Trip {
        final int range, avgSpeed, distance; // NONE when unknown
        final float avgFuel; // NaN when unknown

        Trip(int range, int avgSpeed, int distance, float avgFuel) {
            this.range = range;
            this.avgSpeed = avgSpeed;
            this.distance = distance;
            this.avgFuel = avgFuel;
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof Trip)) return false;
            Trip t = (Trip) o;
            return range == t.range && avgSpeed == t.avgSpeed && distance == t.distance
                    && Float.compare(avgFuel, t.avgFuel) == 0;
        }

        @Override public int hashCode() {
            return Objects.hash(range, avgSpeed, distance, avgFuel);
        }
    }

    static final class Media {
        final String title, artist, source, art, aaApp;
        final boolean playing, controls, seekable;
        /** The playhead, for a session that has one: its length, and where it stood at `updated` (elapsedRealtime). */
        final long duration, position, updated;
        final float speed;

        Media(String title, String artist, String source, boolean playing, boolean controls) {
            this(title, artist, source, playing, controls, "", 0, 0, 0, 0f, false, "");
        }

        Media(String title, String artist, String source, boolean playing, boolean controls, String art,
              long duration, long position, long updated, float speed, boolean seekable) {
            this(title, artist, source, playing, controls, art, duration, position, updated, speed, seekable, "");
        }

        Media(String title, String artist, String source, boolean playing, boolean controls, String art,
              long duration, long position, long updated, float speed, boolean seekable, String aaApp) {
            this.title = title;
            this.artist = artist;
            this.source = source;
            this.playing = playing;
            this.controls = controls;
            this.art = art;
            this.duration = duration;
            this.position = position;
            this.updated = updated;
            this.speed = speed;
            this.seekable = seekable;
            this.aaApp = aaApp != null ? aaApp : "";
        }

        boolean hasProgress() {
            return duration > 0;
        }

        /** Where the playhead is at `now` (SystemClock.elapsedRealtime), clamped to the track. */
        long positionAt(long now) {
            long p = position;
            if (speed != 0f && updated > 0) p += Math.round((now - updated) * speed);
            return Math.max(0, Math.min(duration, p));
        }

        /** Whether another state's playhead is where this one has got to: a seek, or a restart, is not near. */
        boolean playheadNear(Media o, long now) {
            return Math.abs(positionAt(now) - o.positionAt(now)) <= 1200;
        }

        /** Everything but the playhead: that moves on its own, and is compared with playheadNear. */
        @Override public boolean equals(Object o) {
            if (!(o instanceof Media)) return false;
            Media m = (Media) o;
            return playing == m.playing && controls == m.controls && seekable == m.seekable && duration == m.duration
                    && title.equals(m.title) && artist.equals(m.artist) && source.equals(m.source)
                    && art.equals(m.art) && aaApp.equals(m.aaApp);
        }

        @Override public int hashCode() {
            return Objects.hash(title, artist, source, playing, controls, art, duration, seekable, aaApp);
        }
    }

    boolean night, reverse, adb;
    int wifi, temp = NONE, heading = NONE;
    int btState;
    String phone = "";
    /** Android Auto link state: its mode (auto_wireless) once up, AndroidAuto.CONNECTING on the way, else "". */
    String link = "";
    String aaStage = "idle", aaError = "";
    Trip trip;
    Media media;
    String plate = DEFAULT_PLATE;
    int rideFront = DEFAULT_RIDE, rideRear = DEFAULT_RIDE;
    boolean stuntHazards = true;
    CarAccessories.State accessories = CarAccessories.State.DEFAULT;
    boolean autoConnect = true;
    /** Whether Android Auto projection is brought up when a phone connects (off: connects in background). */
    boolean autoOpen = true;
    int aaDensity = 220;
    boolean aaDockRight = false;
    int aaRes = 2; // 1=480p, 2=720p, 3=1080p
    int aaFps = 1; // 1=60fps, 2=30fps

    private final SharedPreferences prefs;
    private String savedTrip = "";

    HomeState(SharedPreferences prefs) {
        this.prefs = prefs;
        // The trip figures and temperature from last time stay until the car reports again. Doors,
        // lights and the like are not remembered: they must show how the car is now.
        String plateSaved = prefs.getString("plate", null);
        if (plateSaved != null && !plateSaved.isEmpty()) plate = PlateRenderer.format(plateSaved);
        rideFront = clampRide(prefs.getInt("rideFront", DEFAULT_RIDE));
        rideRear = clampRide(prefs.getInt("rideRear", DEFAULT_RIDE));
        stuntHazards = prefs.getBoolean("stuntHazards", true);
        accessories = CarAccessories.load(prefs);
        autoConnect = prefs.getBoolean("autoConnect", true);
        autoOpen = prefs.getBoolean("autoOpen", true);
        aaDensity = clampDensity(prefs.getInt("aaDensity", 220));
        aaDockRight = prefs.getBoolean("aaDockRight", false);
        aaRes = clampRes(prefs.getInt("aaRes", 2));
        aaFps = prefs.getInt("aaFps", 1) == 2 ? 2 : 1;
        savedTrip = prefs.getString("trip", "");
        try {
            if (!savedTrip.isEmpty()) {
                JSONObject o = new JSONObject(savedTrip);
                trip = new Trip(o.optInt("range", NONE), o.optInt("avgSpeed", NONE), o.optInt("distance", NONE),
                        o.has("avgFuel") ? (float) o.optDouble("avgFuel") : Float.NaN);
                temp = o.optInt("temp", NONE);
            }
        } catch (JSONException e) {
            trip = null;
        }
    }

    boolean linked() {
        return !link.isEmpty() && !link.equals(AndroidAuto.CONNECTING);
    }

    /** Whether Android Auto navigation integration in the home launcher is enabled (default OFF). */
    boolean isAaNavEnabled() {
        return DriveOptions.isAaNavEnabled();
    }

    private static int clampRide(int mm) {
        return Math.max(RIDE_MIN, Math.min(RIDE_MAX, mm));
    }

    /** Returns the bits of what changed. */
    int apply(String type, String value) {
        switch (type) {
            case "lights": {
                boolean v = "1".equals(value);
                if (v == night) return 0;
                night = v;
                return NIGHT;
            }
            case "reverse": {
                boolean v = "1".equals(value);
                if (v == reverse) return 0;
                reverse = v;
                return REVERSE;
            }
            case "heading": {
                int v = (int) Math.round(parse(value));
                if (v == heading) return 0;
                heading = v;
                return HEADING;
            }
            case "media": {
                Media m = null;
                if (value != null && !value.isEmpty()) {
                    try {
                        JSONObject o = new JSONObject(value);
                        m = new Media(o.optString("title"), o.optString("artist"), o.optString("source"),
                                o.optBoolean("playing"), o.optBoolean("controls"), o.optString("art"),
                                o.optLong("duration"), o.optLong("position"), o.optLong("updated"),
                                (float) o.optDouble("speed", 0), o.optBoolean("seek"), o.optString("aaApp"));
                    } catch (JSONException ignored) {
                    }
                }
                // The playhead moves on its own: only a jump of it (a seek, a new start) is news
                if (Objects.equals(m, media) && (m == null || m.playheadNear(media, SystemClock.elapsedRealtime()))) return 0;
                media = m;
                return MEDIA;
            }
            case "aa": {
                String v = value == null ? "" : value;
                if (v.equals(link)) return 0;
                link = v;
                return LINK;
            }
            case "aa_stage": {
                String v = value == null ? "idle" : value;
                if (v.equals(aaStage)) return 0;
                aaStage = v;
                return LINK;
            }
            case "aa_error": {
                String v = value == null ? "" : value;
                if (v.equals(aaError)) return 0;
                aaError = v;
                return LINK;
            }
            case "bt": {
                int v = (int) parse(value);
                if (v == btState) return 0;
                btState = v;
                return LINK;
            }
            case "phone": {
                String v = value == null ? "" : value;
                if (v.equals(phone)) return 0;
                phone = v;
                return LINK;
            }
            case "wifi": {
                int v = (int) parse(value);
                if (v == wifi) return 0;
                wifi = v;
                return WIFI;
            }
            case "adb": {
                boolean v = "1".equals(value);
                if (v == adb) return 0;
                adb = v;
                return ADB;
            }
            case "plate":
                return setPlate(value);
            case "rideFront":
                return setRide(true, (int) Math.round(parse(value)));
            case "rideRear":
                return setRide(false, (int) Math.round(parse(value)));
            case "frame":
                return frame(value);
            default:
                return 0;
        }
    }

    int setPlate(String raw) {
        String v = PlateRenderer.format(raw);
        if (v.equals(plate)) return 0;
        plate = v;
        prefs.edit().putString("plate", v).apply();
        return PREFS;
    }

    int setRide(boolean front, int mm) {
        mm = clampRide(mm);
        if (front ? mm == rideFront : mm == rideRear) return 0;
        if (front) rideFront = mm;
        else rideRear = mm;
        prefs.edit().putInt(front ? "rideFront" : "rideRear", mm).apply();
        return PREFS;
    }

    int setStuntHazards(boolean on) {
        if (on == stuntHazards) return 0;
        stuntHazards = on;
        prefs.edit().putBoolean("stuntHazards", on).apply();
        return PREFS;
    }

    int setAccessories(CarAccessories.State next) {
        CarAccessories.State clean = next != null ? next : CarAccessories.State.DEFAULT;
        if (clean.equals(accessories)) return 0;
        accessories = clean;
        CarAccessories.save(prefs, clean);
        return PREFS;
    }

    int setAutoConnect(boolean on) {
        if (on == autoConnect) return 0;
        autoConnect = on;
        prefs.edit().putBoolean("autoConnect", on).apply();
        return PREFS;
    }

    int setAutoOpen(boolean on) {
        if (on == autoOpen) return 0;
        autoOpen = on;
        prefs.edit().putBoolean("autoOpen", on).apply();
        return PREFS;
    }

    int setAaDensity(int density) {
        int d = clampDensity(density);
        if (d == aaDensity) return 0;
        aaDensity = d;
        prefs.edit().putInt("aaDensity", d).apply();
        return PREFS;
    }

    int setAaDockRight(boolean right) {
        if (right == aaDockRight) return 0;
        aaDockRight = right;
        prefs.edit().putBoolean("aaDockRight", right).apply();
        return PREFS;
    }

    int setAaRes(int res) {
        int r = clampRes(res);
        if (r == aaRes) return 0;
        aaRes = r;
        prefs.edit().putInt("aaRes", r).apply();
        return PREFS;
    }

    int setAaFps(int fps) {
        int f = fps == 2 ? 2 : 1;
        if (f == aaFps) return 0;
        aaFps = f;
        prefs.edit().putInt("aaFps", f).apply();
        return PREFS;
    }

    private static int clampDensity(int d) {
        return Math.max(120, Math.min(360, d));
    }

    private static int clampRes(int r) {
        return Math.max(1, Math.min(3, r));
    }

    int resetPrefs() {
        return setPlate(DEFAULT_PLATE) | setRide(true, DEFAULT_RIDE) | setRide(false, DEFAULT_RIDE) | setStuntHazards(true);
    }

    private static double parse(String s) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException | NullPointerException e) {
            return 0;
        }
    }

    /** Status frame (type 01): 2E, type, length, 13 data bytes, checksum. See docs/can-api.md. */
    private int frame(String hex) {
        if (hex == null || hex.length() % 2 != 0) return 0;
        int n = hex.length() / 2;
        int[] f = new int[n];
        for (int i = 0; i < n; i++) {
            try {
                f[i] = Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        if (n < 15 || f[0] != 0x2E || f[1] != 0x01 || n != f[2] + 4) return 0;
        int sum = 0;
        for (int i = 1; i < n - 1; i++) sum += f[i];
        if (((sum & 0xFF) ^ 0xFF) != f[n - 1]) return 0;
        int[] d = new int[n - 4];
        System.arraycopy(f, 3, d, 0, d.length);
        int range = word(d, 1), distance = word(d, 3), fuel = word(d, 7);
        int t = d[9] > 127 ? d[9] - 256 : d[9]; // below zero is unverified
        Trip next = new Trip(range, d[0], distance, fuel == NONE ? Float.NaN : fuel / 10f);
        int changed = 0;
        if (!next.equals(trip)) {
            trip = next;
            changed |= TRIP;
        }
        if (t != temp) {
            temp = t;
            changed |= TEMP;
        }
        if (changed != 0) remember();
        return changed;
    }

    private static int word(int[] d, int i) {
        int v = (d[i] << 8) | d[i + 1];
        return v == 0xFFFF ? NONE : v;
    }

    private void remember() {
        try {
            JSONObject o = new JSONObject().put("range", trip.range).put("avgSpeed", trip.avgSpeed)
                    .put("distance", trip.distance).put("temp", temp);
            if (!Float.isNaN(trip.avgFuel)) o.put("avgFuel", trip.avgFuel);
            String next = o.toString();
            if (next.equals(savedTrip)) return;
            savedTrip = next;
            prefs.edit().putString("trip", next).apply();
        } catch (JSONException ignored) {
        }
    }
}
